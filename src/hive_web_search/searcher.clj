(ns hive-web-search.searcher
  "Stratum 8, facade: the composite searcher that FILLS basic-tools-mcp's
   port `basic-tools-mcp.web.search/IWebSearcher`.

   On every search: the query is collected from the text and the port's
   opts (collect/query; the caller's raw params ride along in :params), the
   providers are assembled (every external provider registered right now,
   then the built-in ones), asked in parallel (pipeline/search), merged and
   ranked (promote.merge), and answered as the port's Result:

     {:ok {:query :provider \"composite\" :count
           :results [{:title :url :snippet :position :providers}]
           :answered [ids] :failed [{:provider :reason :message}]
           :warnings [..]}}

   A provider that fails never fails the search; only when EVERY provider
   failed (or none is available) is the answer an Err, whose message names
   each failure, so the host can fall back.

   The emitter (IWebSearchEmitter) is told every hit and the final Result.
   It is a downstream sink: a sink that throws (a hive-events bus with no
   handler for :web-search/result) is caught here and counted in `stats`,
   never allowed to fail the search."
  (:require [basic-tools-mcp.web.search :as bt]
            [clojure.string :as str]
            [hive-dsl.result :as r]
            [hive-web-search.adapter.extension :as extension]
            [hive-web-search.collect :as collect]
            [hive-web-search.pipeline :as pipeline]
            [hive-web-search.port :as port]
            [hive-web-search.promote.merge :as merge]
            [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def searcher-id :hive-web-search/composite)

(defn- emit! [stats f]
  (try (f)
       (catch Throwable t
         (swap! stats #(-> % (update :emitter-failures (fnil inc 0))
                           (assoc :last-emitter-failure (str (.getSimpleName (class t)) ": " (ex-message t))))))))

(defn failure-summary
  "One line naming every failure of ANSWER (a wire answer)."
  [answer]
  (str/join "; " (map (fn [{:keys [provider reason message]}] (str provider " " reason ": " message))
                      (:failed answer))))

(m/=> failure-summary [:=> [:cat s/WireAnswer] :string])

(defn providers
  "The providers asked now: every registered external provider, then
   BUILT-IN (a seq of SearchProviders)."
  [built-in]
  (into (extension/registered) built-in))

(m/=> providers [:=> [:cat [:sequential port/Provider]] [:vector port/Provider]])

(defn run
  "The port's Result for TEXT and OPTS over PROVIDERS, each bounded by
   TIMEOUT-MS."
  [providers text opts timeout-ms]
  (r/let-ok [q (collect/query text opts)]
    (if (empty? providers)
      (r/err :web/no-provider {:message (str "no web search provider is available: mount hive-web-search's "
                                              "DuckDuckGo providers or an addon registered under :"
                                              extension/key-ns "/<id>")})
      (let [answer (merge/->wire (pipeline/search providers q timeout-ms))]
        (if (and (empty? (:answered answer)) (seq (:failed answer)))
          (r/err :web/search-failed {:message (str "every web search provider failed: " (failure-summary answer))
                                     :failed (:failed answer)})
          (r/ok answer))))))

(m/=> run [:=> [:cat [:sequential port/Provider] :any [:maybe :map] pos-int?]
           [:or [:map [:ok s/WireAnswer]] [:map [:error :keyword] [:message :string]]]])

(defrecord CompositeSearcher [built-in-fn timeout-ms stats]
  bt/IWebSearcher
  (-searcher-id [_] searcher-id)
  (-search [_ emitter query opts]
    (let [res (try (run (providers (built-in-fn)) query opts timeout-ms)
                   (catch Throwable t
                     (r/err :web/search-failed {:message (str "composite searcher threw "
                                                             (.getSimpleName (class t)) ": " (ex-message t))})))]
      (swap! stats update (if (r/ok? res) :searches :failures) (fnil inc 0))
      (when (and emitter (satisfies? bt/IWebSearchEmitter emitter))
        (doseq [hit (get-in res [:ok :results])]
          (emit! stats #(bt/-emit-result! emitter hit)))
        (emit! stats #(bt/-emit-done! emitter res)))
      res)))

(defn searcher
  "The composite IWebSearcher. BUILT-IN-FN answers the built-in providers
   (read on every search); TIMEOUT-MS bounds every provider."
  [built-in-fn timeout-ms]
  (->CompositeSearcher built-in-fn timeout-ms (atom {})))

(m/=> searcher [:=> [:cat ifn? pos-int?] [:fn #(satisfies? bt/IWebSearcher %)]])

(defn stats
  "Searches, failures and emitter failures of SEARCHER so far."
  [searcher]
  @(:stats searcher))

(m/=> stats [:=> [:cat [:fn #(instance? CompositeSearcher %)]] :map])
