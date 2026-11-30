(ns hive-web-search.addon-test
  "The addon end to end over stubs: it fills the IWebSearcher port through
   an injected default-searcher port, merges external and built-in
   providers, survives a throwing emitter, is honest in health, and
   restores the previous searcher on shutdown."
  (:require [basic-tools-mcp.web.api :as web-api]
            [basic-tools-mcp.web.search :as bt]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [hive-addon.protocol :as addon]
            [hive-web-search.adapter.extension :as extension]
            [hive-web-search.addon :as sut]
            [hive-web-search.schema :as s]
            [hive-web-search.test-support :as ts]
            [malli.core :as m]))

(defn- clear-providers! []
  (doseq [id (extension/registered-ids)] (extension/deregister! id)))

(use-fixtures :each (fn [t] (clear-providers!) (t) (clear-providers!)))

(def ok-gw-spec
  {:post (constantly {:ok {:status 200 :body (ts/fixture "results.html")}})
   :ddgs (constantly {:ok [{"title" "Y" "href" "https://clojure.org/reference/transducers" "body" ""}]})})

(defn- mount [gw port]
  (let [a (sut/make-addon)]
    (addon/initialize! a {:ddg/gateway gw :search/providers ["ddg-html" "ddgs:yahoo"]
                          :search/port port
                          :search/clock {:now-ms (constantly 1000000) :sleep! (fn [_])}})
    a))

(defn- search [port params]
  (bt/-search ((:get port)) (bt/make-noop-emitter) (get params "query") {:params params}))

(deftest fills-the-port-and-restores-the-previous-searcher
  (let [null (bt/make-null-searcher)
        port (ts/atom-port null)
        a (mount (ts/stub-gateway ok-gw-spec) port)]
    (is (= :hive-web-search/composite (bt/-searcher-id ((:get port)))))
    (is (true? (:installed? (sut/status a))))
    (addon/shutdown! a)
    (is (identical? null ((:get port))))))

(deftest shutdown-leaves-a-later-searcher-alone
  (let [port (ts/atom-port (bt/make-null-searcher))
        a (mount (ts/stub-gateway ok-gw-spec) port)
        later (reify bt/IWebSearcher (-searcher-id [_] :later) (-search [_ _ _ _] {:ok {}}))]
    ((:set! port) later)
    (is (= :degraded (:status (addon/health a))) "health says it was replaced")
    (addon/shutdown! a)
    (is (identical? later ((:get port))))))

(deftest merges-external-and-built-in-providers
  (extension/register! "firecrawl"
                       (constantly {:ok {:hits [{:url "https://clojure.org/reference/transducers/" :title "T" :snippet "s"}
                                                {:url "https://only-firecrawl.org" :title "F"}]}}))
  (let [port (ts/atom-port (bt/make-null-searcher))
        a (mount (ts/stub-gateway ok-gw-spec) port)
        {:keys [ok] :as res} (search port {"query" "clojure transducers" "max_results" 10})]
    (is (m/validate s/WireAnswer ok) (pr-str res))
    (is (= ["firecrawl" "ddg-html" "ddgs:yahoo"] (:answered ok)))
    (is (= "https://clojure.org/reference/transducers/" (:url (first (:results ok)))))
    (is (= ["firecrawl" "ddg-html" "ddgs:yahoo"] (:providers (first (:results ok)))))
    (is (= 4 (:count ok)))
    (is (= :ok (:status (addon/health a))))
    (is (= ["firecrawl"] (get-in (addon/health a) [:details :external])))
    (addon/shutdown! a)))

(deftest a-provider-registered-after-mount-is-asked
  (let [port (ts/atom-port (bt/make-null-searcher))
        a (mount (ts/stub-gateway ok-gw-spec) port)]
    (is (= ["ddg-html" "ddgs:yahoo"] (get-in (search port {"query" "x"}) [:ok :answered])))
    (extension/register! "late" (constantly {:ok {:hits []}}))
    (is (= ["late" "ddg-html" "ddgs:yahoo"] (get-in (search port {"query" "x"}) [:ok :answered])))
    (addon/shutdown! a)))

(deftest challenged-ddg-is-reported-not-fatal
  (extension/register! "firecrawl" (constantly {:ok {:hits [{:url "https://f.org"}]}}))
  (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 202 :body (ts/fixture "anomaly.html")}})
                             :ddgs (constantly {:error :ddgs/failed :message "rate limited"})})
        port (ts/atom-port (bt/make-null-searcher))
        a (mount gw port)
        {:keys [ok]} (search port {"query" "clojure"})]
    (is (= ["firecrawl"] (:answered ok)))
    (is (= {"ddg-html" "ddg/challenged" "ddgs:yahoo" "ddgs/failed"}
           (into {} (map (juxt :provider :reason)) (:failed ok))))
    (testing "the challenged provider cools down and health says so"
      (is (= :degraded (:status (addon/health a))))
      (is (= "provider/cooling-down"
             (:reason (first (filter #(= "ddg-html" (:provider %)) (get-in (search port {"query" "clojure"}) [:ok :failed])))))))
    (addon/shutdown! a)))

(deftest every-provider-failing-is-an-err-the-host-can-fall-back-on
  (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 500 :body ""}})
                             :ddgs (constantly {:error :ddgs/failed :message "down"})})
        port (ts/atom-port (bt/make-null-searcher))
        a (mount gw port)
        res (search port {"query" "x"})]
    (is (= :web/search-failed (:error res)))
    (is (re-find #"ddg-html ddg/http-status" (:message res)))
    (addon/shutdown! a)))

(deftest a-throwing-emitter-never-fails-the-search
  (let [port (ts/atom-port (bt/make-null-searcher))
        a (mount (ts/stub-gateway ok-gw-spec) port)
        {:keys [emitter seen]} (ts/recording-emitter true)
        res (web-api/search ((:get port)) emitter "clojure" {:params {"query" "clojure"}})]
    (is (= 3 (get-in res [:ok :count])))
    (is (= 4 (count @seen)) "every hit and the done event were offered")
    (is (= 4 (get-in (sut/status a) [:stats :emitter-failures])))
    (addon/shutdown! a)))

(deftest missing-python-is-degraded-with-install-command
  (let [gw (ts/stub-gateway {:status {:python/state :degraded :python/executable "/x/python" :python/reused? true
                                      :python/reason "the venv /v is built for Python 3.12 but the interpreter running in this JVM is 3.14"
                                      :python/install "uv venv --python 3.14 /v && uv pip install ..."}})
        a (mount gw (ts/atom-port (bt/make-null-searcher)))
        h (addon/health a)]
    (is (= :degraded (:status h)))
    (is (re-find #"built for Python 3\.12.*uv venv --python 3\.14" (first (get-in h [:details :problems]))))
    (addon/shutdown! a)))

(deftest bad-params-answer-an-error
  (let [port (ts/atom-port (bt/make-null-searcher))
        a (mount (ts/stub-gateway {}) port)]
    (is (= :params/invalid-list (:error (search port {"query" "x" "allowed_domains" 7}))))
    (addon/shutdown! a)))

(deftest the-real-default-port-is-filled-and-restored
  (let [before (web-api/default-searcher)
        a (sut/make-addon)]
    (addon/initialize! a {:ddg/gateway (ts/stub-gateway ok-gw-spec)})
    (is (= :hive-web-search/composite (bt/-searcher-id (web-api/default-searcher))))
    (addon/shutdown! a)
    (is (identical? before (web-api/default-searcher)))))
