(ns hive-web-search.web-test
  "The composite offered as a `web search` handler through
   registry.extension, and withdrawn on shutdown."
  (:require [basic-tools-mcp.web.search :as bt]
            [clojure.data.json :as json]
            [clojure.test :refer [deftest is testing]]
            [hive-addon.protocol :as addon]
            [hive-addon.registry.extension :as ext]
            [hive-web-search.addon :as sut]
            [hive-web-search.test-support :as ts]
            [hive-web-search.web :as web]))

(deftest the-addon-offers-and-withdraws-the-handler
  (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 200 :body (ts/fixture "results.html")}})
                             :ddgs (constantly {:ok []})})
        a (sut/make-addon)]
    (addon/initialize! a {:ddg/gateway gw :search/port (ts/atom-port (bt/make-null-searcher))
                          :search/clock {:now-ms (constantly 0) :sleep! (fn [_])}})
    (let [h (ext/get-extension web/handler-key)
          resp (h {"query" "clojure transducers" "max_results" "2" "categories" "github"})
          body (json/read-str (get-in resp [:content 0 :text]) :key-fn keyword)]
      (is (not (:isError resp)))
      (is (= 2 (:count body)))
      (is (= ["ddg-html"] (:providers (first (:results body)))))
      (is (= ["ddg-html" "ddgs:yahoo"] (:answered body))))
    (testing "an Err is an MCP error with its message"
      (is (:isError ((ext/get-extension web/handler-key) {"query" ""}))))
    (addon/shutdown! a)
    (is (nil? (ext/get-extension web/handler-key)))))
