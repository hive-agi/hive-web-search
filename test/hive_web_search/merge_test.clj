(ns hive-web-search.merge-test
  "Merge, de-duplication and ranking: examples and properties."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check.clojure-test :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [hive-web-search.promote.merge :as merge]
            [hive-web-search.promote.url :as url]
            [hive-web-search.schema :as s]
            [hive-web-search.test-support :as ts]
            [malli.core :as m]))

(deftest agreement-ranks-first
  (let [q (ts/query)
        out (merge/merge-answers
             q [["a" {:ok {:answer/provider "a" :answer/hits [(ts/hit "a" 1 "https://one.org/") (ts/hit "a" 2 "https://two.org")]}}]
                ["b" {:ok {:answer/provider "b" :answer/hits [(ts/hit "b" 1 "http://www.two.org/#x")]}}]
                ["c" {:error :ddg/challenged :message "challenge"}]])]
    (is (m/validate s/MergedAnswer out))
    (is (= ["https://two.org" "https://one.org/"] (mapv :url (:results out))))
    (is (= ["a" "b"] (:providers (first (:results out)))))
    (is (= ["a" "b"] (:answered out)))
    (is (= [{:failure/provider "c" :failure/reason :ddg/challenged :failure/message "challenge"}] (:failed out)))))

(deftest a-page-several-providers-agree-on-outranks-any-single-provider-top-hit
  (testing "the live case: an off-topic page ranked 1st by one engine fell to 3rd, below agreed pages"
    (let [out (merge/merge-answers
               (ts/query)
               [["firecrawl" (ts/answer "firecrawl" "https://off-topic.example/" "https://clojure.org/x" "https://agreed.org/y")]
                ["ddg-html" (ts/answer "ddg-html" "https://other.org" "https://x.org" "https://y.org" "https://z.org"
                                       "https://w.org" "https://v.org" "https://u.org" "https://agreed.org/y")]
                ["ddgs:yahoo" (ts/answer "ddgs:yahoo" "https://clojure.org/x/")]])]
      (is (= ["https://clojure.org/x" "https://agreed.org/y"] (mapv :url (take 2 (:results out)))))
      (is (every? #(< 1 (count (:providers %))) (take 2 (:results out))))
      (is (= 1 (count (:providers (nth (:results out) 2))))))))

(deftest fused-rank-breaks-agreement-ties
  (testing "two pages each agreed by two providers: the one both placed high wins"
    (let [out (merge/merge-answers
               (ts/query)
               [["a" (ts/answer "a" "https://low.org" "https://x1.org" "https://x2.org" "https://high.org")]
                ["b" (ts/answer "b" "https://high.org" "https://x3.org" "https://x4.org" "https://low.org")]
                ["c" (ts/answer "c" "https://high.org")]])]
      (is (= "https://high.org" (:url (first (:results out)))))))
  (testing "same agreement, unequal fused rank"
    (let [out (merge/merge-hits (ts/query) (concat (:answer/hits (:ok (ts/answer "a" "https://p.org" "https://q.org")))
                                                   (:answer/hits (:ok (ts/answer "b" "https://q.org" "https://p.org"))))) ]
      (is (= ["https://p.org" "https://q.org"] (mapv :url out)) "ties fall to best position, then first appearance"))))

(deftest domain-filters
  (let [hits [(ts/hit "a" 1 "https://docs.clojure.org/x") (ts/hit "a" 2 "https://evil.com/y")]]
    (is (= ["https://docs.clojure.org/x"]
           (mapv :url (merge/merge-hits (ts/query {:query/allowed-domains ["clojure.org"]}) hits))))
    (is (= ["https://docs.clojure.org/x"]
           (mapv :url (merge/merge-hits (ts/query {:query/blocked-domains ["evil.com"]}) hits))))))

(deftest wire-shape
  (let [w (merge/->wire (merge/merge-answers (ts/query) [["a" (ts/answer "a" "https://a.org")]
                                                          ["b" {:error :ddg/challenged :message "m"}]]))]
    (is (m/validate s/WireAnswer w))
    (is (= "composite" (:provider w)))
    (is (= [{:provider "b" :reason "ddg/challenged" :message "m"}] (:failed w)))
    (is (not (contains? w :warnings)))))

(def gen-url
  (gen/let [host (gen/elements ["a.org" "www.a.org" "b.net" "c.io"])
            scheme (gen/elements ["http" "https"])
            path (gen/elements ["" "/" "/x" "/x/" "/y"])
            frag (gen/elements ["" "#f"])]
    (str scheme "://" host path frag)))

(def gen-outcomes
  (gen/vector
   (gen/let [id (gen/elements ["p1" "p2" "p3"])
             ok? gen/boolean
             urls (gen/vector gen-url 0 6)]
     [id (if ok?
           {:ok {:answer/provider id
                 :answer/hits (vec (map-indexed (fn [i u] (ts/hit id (inc i) u)) urls))}}
           {:error :x/failed :message "down"})])
   0 4))

(defspec merged-urls-are-unique 200
  (prop/for-all [outcomes gen-outcomes]
    (let [out (merge/merge-answers (ts/query {:query/max-results 25}) outcomes)
          keys (map (comp url/dedupe-key :url) (:results out))]
      (and (m/validate s/MergedAnswer out)
           (= (count keys) (count (set keys)))))))

(defspec every-input-url-survives-once 200
  (prop/for-all [outcomes gen-outcomes]
    (let [out (merge/merge-answers (ts/query {:query/max-results 25}) outcomes)
          in (set (for [[_ res] outcomes h (get-in res [:ok :answer/hits])] (url/dedupe-key (:hit/url h))))]
      (= in (set (map (comp url/dedupe-key :url) (:results out)))))))

(defspec every-provider-is-answered-or-failed 200
  (prop/for-all [outcomes gen-outcomes]
    (let [out (merge/merge-answers (ts/query) outcomes)]
      (= (count outcomes) (+ (count (:answered out)) (count (:failed out)))))))

(defspec positions-are-1-to-n-and-capped 200
  (prop/for-all [outcomes gen-outcomes
                 n (gen/choose 1 25)]
    (let [{:keys [results]} (merge/merge-answers (ts/query {:query/max-results n}) outcomes)]
      (and (<= (count results) n)
           (= (range 1 (inc (count results))) (map :position results))))))

(defspec agreement-never-decreases-down-the-list 200
  (prop/for-all [outcomes gen-outcomes]
    (let [{:keys [results]} (merge/merge-answers (ts/query {:query/max-results 25}) outcomes)
          agreement (map (comp count :providers) results)]
      (= agreement (sort > agreement)))))

(defspec merge-is-deterministic 100
  (prop/for-all [outcomes gen-outcomes]
    (let [q (ts/query {:query/max-results 25})]
      (= (merge/merge-answers q outcomes) (merge/merge-answers q outcomes)))))
