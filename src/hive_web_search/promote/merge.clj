(ns hive-web-search.promote.merge
  "Stratum 4, promote (pure): many providers' Results as one answer.

   De-duplicated by `url/dedupe-key`. Ranked by, in order:

     1. agreement: how many providers returned the URL. A page several
        independent engines agree on always outranks a page only one
        returned, whatever position that one engine gave it;
     2. fused rank: reciprocal-rank fusion, the sum over providers of
        1/(rrf-k + position), so among equally agreed pages the ones every
        provider placed high come first;
     3. the best position any provider gave it, then first appearance in
        provider order, so the order is total and does not depend on which
        provider answered first in wall time.

   Domain filters are applied here, after the merge, because not every
   provider can express them."
  (:require [hive-dsl.result :as r]
            [hive-web-search.promote.url :as url]
            [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def rrf-k
  "The reciprocal-rank-fusion constant (60 in the original paper)."
  60)

(defn failure
  "The Failure of PROVIDER for an Err RESULT."
  [provider result]
  {:failure/provider provider
   :failure/reason (:error result)
   :failure/message (or (:message result) (str (:error result)))})

(m/=> failure [:=> [:cat s/ProviderId s/Err] s/Failure])

(defn- fold-hit [acc [order {:hit/keys [url title snippet provider position]}]]
  (let [k (url/dedupe-key url)]
    (if-let [{:keys [providers] :as seen} (get-in acc [:by-key k])]
      (assoc-in acc [:by-key k]
                (cond-> (assoc seen :best (min (:best seen) position))
                  (not (some #{provider} providers))
                  (-> (update :providers conj provider)
                      (update :fused + (/ 1.0 (+ rrf-k position))))
                  (and (empty? (:snippet seen)) (seq snippet)) (assoc :snippet snippet)
                  (and (empty? (:title seen)) (seq title)) (assoc :title title)))
      (-> acc
          (update :order conj k)
          (assoc-in [:by-key k] {:title title :url url :snippet snippet :providers [provider]
                                 :fused (/ 1.0 (+ rrf-k position))
                                 :best position :first order})))))

(defn- allowed? [{:query/keys [allowed-domains blocked-domains]} u]
  (and (or (empty? allowed-domains) (some #(url/on-domain? % u) allowed-domains))
       (not-any? #(url/on-domain? % u) blocked-domains)))

(defn rank-key
  "The sort key of one folded hit: agreement, fused rank, best position,
   first appearance (ascending sort)."
  [{:keys [providers fused best first]}]
  [(- (count providers)) (- fused) best first])

(m/=> rank-key [:=> [:cat [:map [:providers [:vector :string]] [:fused number?] [:best :int] [:first :int]]]
                [:tuple :int number? :int :int]])

(defn merge-hits
  "HITS (provider order) de-duplicated, filtered by QUERY's domains, ranked
   and cut to its :query/max-results, positions renumbered from 1."
  [query hits]
  (let [{:keys [order by-key]} (reduce fold-hit {:order [] :by-key {}} (map-indexed vector hits))]
    (->> order
         (map by-key)
         (filter #(allowed? query (:url %)))
         (sort-by rank-key)
         (take (:query/max-results query))
         (map-indexed (fn [i h] (-> (select-keys h [:title :url :snippet :providers])
                                    (assoc :position (inc i)))))
         vec)))

(m/=> merge-hits [:=> [:cat s/Query [:sequential s/Hit]] [:vector s/MergedHit]])

(defn merge-answers
  "OUTCOMES, [[provider-id Result] ...] in provider order, as the
   MergedAnswer for QUERY: every Ok's hits merged, every Err a Failure."
  [query outcomes]
  (let [oks (keep (fn [[_ res]] (when (r/ok? res) (:ok res))) outcomes)
        results (merge-hits query (mapcat :answer/hits oks))]
    {:query (:query/text query)
     :count (count results)
     :results results
     :answered (mapv :answer/provider oks)
     :failed (into [] (keep (fn [[id res]] (when (r/err? res) (failure id res)))) outcomes)
     :warnings (into [] (mapcat :answer/warnings) oks)}))

(m/=> merge-answers [:=> [:cat s/Query [:sequential s/Outcome]] s/MergedAnswer])

(defn- reason-text [reason]
  (if (namespace reason) (str (namespace reason) "/" (name reason)) (name reason)))

(defn ->wire
  "ANSWER as the IWebSearcher :ok the caller reads: basic-tools-mcp's
   {:query :results :provider} shape (provider \"composite\"), each failure
   as {provider reason message} with the reason as \"ns/name\" text,
   :warnings only when there are."
  [answer]
  (let [failed (mapv (fn [{:failure/keys [provider reason message]}]
                       {:provider provider :reason (reason-text reason) :message message})
                     (:failed answer))]
    (cond-> (assoc answer :failed failed :provider "composite")
      (empty? (:warnings answer)) (dissoc :warnings))))

(m/=> ->wire [:=> [:cat s/MergedAnswer] s/WireAnswer])

(defn all-failed?
  "Did every provider fail (and at least one was asked)?"
  [answer]
  (and (empty? (:answered answer)) (seq (:failed answer)) true))

(m/=> all-failed? [:=> [:cat s/MergedAnswer] [:maybe :boolean]])
