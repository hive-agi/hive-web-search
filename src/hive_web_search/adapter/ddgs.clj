(ns hive-web-search.adapter.ddgs
  "Stratum 7, adapter: one backend of the ddgs library as a SearchProvider.

   ddgs 9.16.1 backends: brave, duckduckgo, grokipedia, mojeek, startpage,
   wikipedia, yahoo (bing and google are not valid in this version). Region
   and time range map to its region and timelimit (d/w/m/y)."
  (:require [hive-dsl.result :as r]
            [hive-web-search.port :as port]
            [hive-web-search.promote.answer :as answer]
            [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def backends #{"brave" "duckduckgo" "grokipedia" "mojeek" "startpage" "wikipedia" "yahoo"})

(def Backend [:and :string [:fn {:error/message "must be a ddgs backend"} backends]])

(def time-range->timelimit {"day" "d" "week" "w" "month" "m" "year" "y"})

(defn provider-id [backend] (str "ddgs:" backend))

(m/=> provider-id [:=> [:cat :string] s/ProviderId])

(def default-region
  "ddgs's own default region. DuckDuckGo's \"wt-wt\" (no region) is not one
   ddgs understands: measured, yahoo answered no results for it and 7 for
   us-en, and the wikipedia backend built the host wt.wikipedia.org."
  "us-en")

(defn ddgs-region
  "The ddgs region for a Query REGION: `default-region` for \"wt-wt\"."
  [region]
  (if (= "wt-wt" region) default-region region))

(m/=> ddgs-region [:=> [:cat s/Region] s/Region])

(defn ddgs-request
  "The DdgsRequest QUERY makes on BACKEND."
  [backend {:query/keys [text region time-range max-results]}]
  {:query text :backend backend :region (ddgs-region region)
   :timelimit (time-range->timelimit time-range) :max-results max-results})

(m/=> ddgs-request [:=> [:cat :string s/Query] s/DdgsRequest])

(defrecord DdgsProvider [gateway backend]
  port/SearchProvider
  (-provider-id [_] (provider-id backend))
  (-search [_ query]
    (r/bind (port/ddgs-text gateway (ddgs-request backend query))
            #(answer/ddgs->answer (provider-id backend) %))))

(defn provider
  [gateway backend]
  (->DdgsProvider gateway backend))

(m/=> provider [:=> [:cat port/Gateway Backend] port/Provider])
