(ns hive-web-search.pipeline
  "Stratum 5, pipeline: providers -> one MergedAnswer.

     fan-out   every provider asked in parallel on bounded futures, each
               answer awaited at most :timeout-ms after the fan-out began;
               a provider that times out or throws is an Err like any
               other, never the search's
     polite    a SearchProvider decorator applying promote.polite's
               decisions (rate gap, growing cooldown after a challenge)
               with its own state atom and an injected clock/sleep
     search    fan-out then promote.merge

   No Python, no network: those are behind the providers."
  (:require [hive-dsl.result :as r]
            [hive-web-search.port :as port]
            [hive-web-search.promote.merge :as merge]
            [hive-web-search.promote.polite :as polite]
            [hive-web-search.schema :as s]
            [malli.core :as m])
  (:import (java.util.concurrent Callable ExecutorService Executors Future ThreadFactory TimeUnit TimeoutException)))

;; SPDX-License-Identifier: MIT

(defonce ^:private ^ExecutorService pool
  (Executors/newCachedThreadPool
   (reify ThreadFactory
     (newThread [_ runnable]
       (doto (Thread. ^Runnable runnable "hive-web-search-fanout") (.setDaemon true))))))

(defn fan-out
  "[[provider-id Result] ...] in PROVIDERS order, each provider asked QUERY
   in parallel and awaited until TIMEOUT-MS after the fan-out began."
  [providers query timeout-ms]
  (let [start (System/nanoTime)
        futs (mapv (fn [p] [(port/provider-id p) (.submit pool ^Callable (fn [] (port/search p query)))])
                   providers)]
    (mapv (fn [[id ^Future fut]]
            (let [left (max 0 (- timeout-ms (quot (- (System/nanoTime) start) 1000000)))]
              [id (try (.get fut left TimeUnit/MILLISECONDS)
                       (catch TimeoutException _
                         (.cancel fut true)
                         (r/err :provider/timeout {:message (str "no answer within " timeout-ms " ms")}))
                       (catch Throwable t
                         (r/err :provider/threw {:message (str (ex-message t))})))]))
          futs)))

(m/=> fan-out [:=> [:cat [:sequential port/Provider] s/Query pos-int?] [:vector s/Outcome]])

(defn search
  "The MergedAnswer of PROVIDERS for QUERY."
  [providers query timeout-ms]
  (merge/merge-answers query (fan-out providers query timeout-ms)))

(m/=> search [:=> [:cat [:sequential port/Provider] s/Query pos-int?] s/MergedAnswer])

(defrecord PoliteProvider [inner policy state now-ms sleep!]
  port/SearchProvider
  (-provider-id [_] (port/provider-id inner))
  (-search [_ query]
    (locking state
      (let [{:keys [decision wait-ms reason message]} (polite/admit policy @state (now-ms))]
        (if (= :skip decision)
          (r/err reason {:message message})
          (do (when (= :wait decision) (sleep! wait-ms))
              (swap! state polite/sent (now-ms))
              (let [res (port/search inner query)]
                (swap! state #(polite/answered policy % res (now-ms)))
                res)))))))

(defn polite
  "INNER behind the politeness POLICY. STATE is a PoliteState atom (shared by
   every provider that hits the same site); NOW-MS and SLEEP! are the clock,
   injected so tests drive time."
  [inner policy state now-ms sleep!]
  (->PoliteProvider inner policy state now-ms sleep!))

(m/=> polite [:=> [:cat port/Provider polite/Policy :any ifn? ifn?] port/Provider])

(defn cooldown
  "The cooldown a polite provider's STATE reports at NOW-MS, or nil."
  [state now-ms]
  (let [{:keys [cooldown-until-ms cooldown-reason strikes]} @state]
    (when (and cooldown-until-ms (< now-ms cooldown-until-ms))
      {:until-ms cooldown-until-ms :reason cooldown-reason :strikes (or strikes 0)})))

(m/=> cooldown [:=> [:cat :any :int] [:maybe [:map [:until-ms :int] [:reason [:maybe :keyword]] [:strikes :int]]]])
