(ns hive-web-search.promote.answer
  "Stratum 4, promote (pure): each provider's raw output as a ProviderAnswer.

     page->answer  a fetched DuckDuckGo HTML page (status + body)
     ddgs->answer  ddgs text() rows
     ext->answer   what an external provider fn (registry.extension) answered

   Every function answers a hive-dsl Result: a challenge, an unreadable page
   or a provider error is an Err with a :reason the pipeline reports, never
   an exception and never a silent []."
  (:require [clojure.string :as str]
            [hive-dsl.result :as r]
            [hive-web-search.promote.html :as html]
            [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def max-message-chars 300)

(defn trim-message
  "TEXT as one caller-facing line: first non-blank line, capped."
  [text]
  (let [line (or (first (remove str/blank? (str/split-lines (str text)))) "")
        line (str/trim line)]
    (if (> (count line) max-message-chars)
      (str (subs line 0 (dec max-message-chars)) "…")
      line)))

(m/=> trim-message [:=> [:cat [:maybe :string]] :string])

(defn- hits [provider rows]
  (into []
        (map-indexed (fn [i {:keys [title href snippet]}]
                       {:hit/title (str title) :hit/url (str href) :hit/snippet (str snippet)
                        :hit/provider provider :hit/position (inc i)}))
        rows))

(defn page->answer
  "PROVIDER's answer from DuckDuckGo's RESPONSE {:status :body}. HTTP 202 or
   the anomaly page is :ddg/challenged; any other non-200 is :ddg/http-status;
   a page with no recognisable result block is :ddg/unrecognized-page."
  [provider {:keys [status body]}]
  (let [{:page/keys [kind rows]} (html/parse-page body)]
    (cond
      (or (= 202 status) (= :anomaly kind))
      (r/err :ddg/challenged
             {:message (str "DuckDuckGo answered its bot challenge (HTTP " status ")")})

      (not= 200 status)
      (r/err :ddg/http-status {:message (str "DuckDuckGo answered HTTP " status)})

      (= :unrecognized kind)
      (r/err :ddg/unrecognized-page
             {:message "DuckDuckGo's page has no result block this parser knows (markup changed?)"})

      :else
      (r/ok {:answer/provider provider :answer/hits (hits provider rows)}))))

(m/=> page->answer [:=> [:cat s/ProviderId s/HttpResponse] s/AnswerResult])

(defn ddgs->answer
  "PROVIDER's answer from ddgs text() ROWS ({\"title\" \"href\" \"body\"})."
  [provider rows]
  (r/ok {:answer/provider provider
         :answer/hits (hits provider
                            (for [row rows
                                  :let [href (get row "href")]
                                  :when (and (string? href) (not (str/blank? href)))]
                              {:title (get row "title" "") :href href :snippet (get row "body" "")}))}))

(m/=> ddgs->answer [:=> [:cat s/ProviderId [:sequential s/DdgsRow]] s/AnswerResult])

(defn- text [x] (if (string? x) x ""))

(defn- hits* [provider rows]
  (hits provider (for [{:keys [url title snippet]} rows
                       :when (and (string? url) (not (str/blank? url)))]
                   {:title (text title) :href url :snippet (text snippet)})))

(defn ext->answer
  "PROVIDER's answer from RESULT, what an external provider fn returned: an
   Ok of ExtAnswer, an Err, or anything else (:provider/bad-answer). Hits
   without a URL are dropped; warnings are prefixed with the provider id."
  [provider result]
  (cond
    (and (map? result) (keyword? (:error result)))
    (r/err (:error result) {:message (trim-message (or (:message result) (str (:error result))))})

    (and (map? result) (m/validate s/ExtAnswer (:ok result)))
    (let [{:keys [hits warnings]} (:ok result)]
      (r/ok (cond-> {:answer/provider provider
                     :answer/hits (hits* provider hits)}
              (seq warnings) (assoc :answer/warnings (mapv #(str provider ": " %) (filter string? warnings))))))

    :else
    (r/err :provider/bad-answer
           {:message (str provider " answered neither {:ok {:hits [...]}} nor {:error kw}")})))

(m/=> ext->answer [:=> [:cat s/ProviderId :any] s/AnswerResult])
