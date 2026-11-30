(ns hive-web-search.adapter.ddg-html
  "Stratum 7, adapter: DuckDuckGo's HTML result page as a SearchProvider.

   One form POST per query page to html.duckduckgo.com/html/ (fields q, b,
   kl, plus df for a time range), fetched through the PythonGateway
   (curl_cffi impersonating a browser: DuckDuckGo rejects by TLS
   fingerprint). The page is parsed in Clojure (promote.html); Python only
   fetches.

   The challenge is intermittent per request, so a challenged request is
   retried ONCE with the next impersonation profile (promote.polite
   /retry-profile) before the challenge is reported (and the politeness
   decorator starts its cooldown)."
  (:require [clojure.string :as str]
            [hive-dsl.result :as r]
            [hive-web-search.port :as port]
            [hive-web-search.promote.answer :as answer]
            [hive-web-search.promote.polite :as polite]
            [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def provider-id "ddg-html")

(def endpoint "https://html.duckduckgo.com/html/")

(def time-range->df {"day" "d" "week" "w" "month" "m" "year" "y"})

(defn form-request
  "The FormRequest QUERY makes, impersonating PROFILE."
  [{:query/keys [text region time-range]} profile]
  {:url endpoint
   :fields (cond-> {"q" text "b" "" "kl" region}
             time-range (assoc "df" (time-range->df time-range)))
   :headers {"Referer" "https://html.duckduckgo.com/"}
   :impersonate profile})

(m/=> form-request [:=> [:cat s/Query s/Profile] s/FormRequest])

(defn- attempt [gateway query profile]
  (r/bind (port/post-form gateway (form-request query profile))
          #(answer/page->answer provider-id %)))

(defrecord DdgHtmlProvider [gateway profiles]
  port/SearchProvider
  (-provider-id [_] provider-id)
  (-search [_ query]
    (loop [tried [(first profiles)]
           res (attempt gateway query (first profiles))]
      (let [next-profile (when (= :ddg/challenged (:error res)) (polite/retry-profile profiles tried))]
        (if next-profile
          (recur (conj tried next-profile) (attempt gateway query next-profile))
          (cond-> res
            (and (= :ddg/challenged (:error res)) (> (count tried) 1))
            (update :message str " with profiles " (str/join ", " tried))))))))

(defn provider
  "DuckDuckGo HTML over GATEWAY, impersonating PROFILES in order (the first
   for every request, the next for the one retry after a challenge)."
  [gateway profiles]
  (->DdgHtmlProvider gateway (vec profiles)))

(m/=> provider [:=> [:cat port/Gateway [:vector {:min 1} s/Profile]] port/Provider])
