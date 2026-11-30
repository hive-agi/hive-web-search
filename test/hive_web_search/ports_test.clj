(ns hive-web-search.ports-test
  "Port contract tests: every SearchProvider answers a Result of a
   ProviderAnswer and never throws; adapters over a stub gateway; the
   fan-out never lets one provider fail the search; collect's params."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [hive-addon.registry.extension :as ext]
            [hive-web-search.adapter.ddg-html :as ddg-html]
            [hive-web-search.adapter.ddgs :as ddgs]
            [hive-web-search.adapter.extension :as extension]
            [hive-web-search.collect :as collect]
            [hive-web-search.pipeline :as pipeline]
            [hive-web-search.port :as port]
            [hive-web-search.schema :as s]
            [hive-web-search.test-support :as ts]
            [malli.core :as m]))

(defn- clear-providers! []
  (doseq [id (extension/registered-ids)] (extension/deregister! id)))

(use-fixtures :each (fn [t] (clear-providers!) (t) (clear-providers!)))

(def profiles ["firefox" "chrome"])

(defn- contract-holds? [provider]
  (let [res (port/search provider (ts/query))]
    (and (m/validate s/AnswerResult res)
         (m/validate s/ProviderId (port/provider-id provider)))))

(deftest every-adapter-meets-the-provider-contract
  (let [ok-gw (ts/stub-gateway {:post (constantly {:ok {:status 200 :body (ts/fixture "results.html")}})
                                :ddgs (constantly {:ok [{"title" "T" "href" "https://a.org" "body" "B"}]})})
        bad-gw (ts/stub-gateway {:post (constantly {:ok {:status 202 :body (ts/fixture "anomaly.html")}})
                                 :ddgs (constantly {:error :ddgs/failed :message "boom"})})]
    (doseq [p [(ddg-html/provider ok-gw profiles) (ddgs/provider ok-gw "yahoo")
               (ddg-html/provider bad-gw profiles) (ddgs/provider bad-gw "yahoo")
               (extension/provider "firecrawl" (constantly {:ok {:hits [{:url "https://x.org" :title "X"}]}}))
               (extension/provider "firecrawl" (constantly {:error :web/search-failed :message "Firecrawl request failed."}))
               (extension/provider "firecrawl" (fn [_] (throw (ex-info "kaput" {}))))
               (extension/provider "firecrawl" (constantly nil))
               (ts/stub-provider "thrower" (fn [_] (throw (RuntimeException. "x"))))]]
      (is (contract-holds? p) (str (port/provider-id p))))))

(deftest ddg-html-sends-one-polite-form
  (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 200 :body (ts/fixture "results.html")}})})
        res (port/search (ddg-html/provider gw profiles) (ts/query {:query/time-range "week" :query/region "de-de"}))]
    (is (= 3 (count (get-in res [:ok :answer/hits]))))
    (is (= [[:post-form {:url "https://html.duckduckgo.com/html/"
                         :fields {"q" "clojure transducers" "b" "" "kl" "de-de" "df" "w"}
                         :headers {"Referer" "https://html.duckduckgo.com/"}
                         :impersonate "firefox"}]]
           @(:calls gw)))))

(deftest ddgs-maps-filters
  (let [gw (ts/stub-gateway {:ddgs (constantly {:ok [{"title" "T" "href" "https://a.org" "body" "B"} {"href" ""}]})})
        res (port/search (ddgs/provider gw "yahoo") (ts/query {:query/time-range "month"}))]
    (is (= ["https://a.org"] (mapv :hit/url (get-in res [:ok :answer/hits]))))
    (is (= "ddgs:yahoo" (get-in res [:ok :answer/provider])))
    (is (= {:query "clojure transducers" :backend "yahoo" :region "us-en" :timelimit "m" :max-results 10}
           (second (first @(:calls gw))))
        "no region (wt-wt) is sent as ddgs's own default, us-en")
    (is (= "de-de" (:region (ddgs/ddgs-request "yahoo" (ts/query {:query/region "de-de"})))))))

(deftest external-providers-are-read-from-the-registry-on-every-call
  (is (= [] (extension/registered-ids)))
  (let [seen (atom nil)]
    (extension/register! "firecrawl" (fn [req] (reset! seen req) {:ok {:hits [{:url "https://f.org"}]}}))
    (ext/register! :other/thing (constantly 1))
    (is (= ["firecrawl"] (extension/registered-ids)) "only the web-search.provider namespace counts")
    (let [[p] (extension/registered)
          q (ts/query {:query/params {"query" "q" "categories" "research" :scrape_results true}
                       :query/time-range "year"})]
      (is (= ["https://f.org"] (mapv :hit/url (get-in (port/search p q) [:ok :answer/hits]))))
      (testing "the provider gets plain data, its own params untouched"
        (is (m/validate s/ExtRequest @seen))
        (is (= {"query" "q" "categories" "research" :scrape_results true} (:params @seen)))
        (is (= "year" (:time-range @seen)))))
    (extension/deregister! "firecrawl")
    (ext/deregister! :other/thing)
    (is (= [] (extension/registered)))))

(deftest a-failing-provider-never-fails-the-search
  (let [slow (ts/stub-provider "slow" (fn [_] (Thread/sleep 2000) {:ok {:answer/provider "slow" :answer/hits []}}))
        good (ts/stub-provider "good" (constantly (ts/answer "good" "https://a.org")))
        boom (ts/stub-provider "boom" (fn [_] (throw (ex-info "boom" {}))))
        out (pipeline/search [slow good boom] (ts/query) 300)]
    (is (= ["https://a.org"] (mapv :url (:results out))))
    (is (= ["good"] (:answered out)))
    (is (= {"slow" :provider/timeout "boom" :provider/threw}
           (into {} (map (juxt :failure/provider :failure/reason)) (:failed out))))))

(deftest collect-reads-opts-and-params
  (doseq [v [["w3.org" "mdn.io"] "[\"w3.org\",\"mdn.io\"]" "w3.org, mdn.io" "w3.org mdn.io"]]
    (is (= ["w3.org" "mdn.io"] (get-in (collect/query "x" {:params {"allowed_domains" v}}) [:ok :query/allowed-domains]))
        (pr-str v)))
  (testing "an explicit opts value wins over the same raw param"
    (is (= ["a.org"] (get-in (collect/query "x" {:allowed-domains ["a.org"] :params {"allowed_domains" "b.org"}})
                             [:ok :query/allowed-domains])))
    (is (= 3 (get-in (collect/query "x" {:max-results 3 :params {"max_results" 9}}) [:ok :query/max-results]))))
  (is (= ["w3.org"] (get-in (collect/query "x" {:params {:blocked_domains "w3.org"}}) [:ok :query/blocked-domains])))
  (is (= :params/invalid-list (:error (collect/query "x" {:params {"allowed_domains" 3}}))))
  (is (= :params/invalid (:error (collect/query "" {}))))
  (is (= :params/invalid (:error (collect/query nil nil))))
  (let [params {"query" "x" "max_results" "5" "country" "DE" "lang" "de" "time_range" "day" "categories" ["github"]}]
    (is (= {:query/text "x" :query/max-results 5 :query/region "de-de" :query/time-range "day"
            :query/allowed-domains [] :query/blocked-domains [] :query/params params}
           (:ok (collect/query "x" {:params params}))))))

(deftest settings-defaults-and-validation
  (let [{:keys [ok]} (collect/settings {} "/home/u")]
    (is (= "/home/u/.local/share/hive-web-search/venv/bin/python" (:ddg/python ok)))
    (is (= [30000 120000 600000] (:ddg/cooldown-steps-ms ok)))
    (is (m/validate s/Settings ok)))
  (is (= "/v/bin/python" (get-in (collect/settings {:ddg/venv "/v"} "/h") [:ok :ddg/python])))
  (is (= ["chrome"] (get-in (collect/settings {:ddg/impersonate "chrome"} "/h") [:ok :ddg/impersonate])))
  (is (= :config/invalid (:error (collect/settings {:ddg/min-gap-ms -1} "/h")))))
