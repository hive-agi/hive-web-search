(ns ^:live hive-web-search.live-test
  "OPT-IN live test: real DuckDuckGo through the embedded CPython, merged by
   the composite with a stub external provider. Skipped by default
   (tests.edn :unit skips ^:live). Run it with
     clojure -M:test:live
   after provisioning the venv (README); HIVE_WEB_SEARCH_VENV names a venv
   other than the default. It asserts the plumbing, and
   reports, rather than fails on, a DuckDuckGo challenge: whether the
   current exit IP is challenged is not this code's property."
  (:require [basic-tools-mcp.web.search :as bt]
            [clojure.test :refer [deftest is]]
            [hive-addon.protocol :as addon]
            [hive-web-search.adapter.extension :as extension]
            [hive-web-search.addon :as sut]
            [hive-web-search.test-support :as ts]))

(deftest ^:live real-duckduckgo-through-the-composite
  (extension/register! "stub-upstream"
                       (constantly {:ok {:hits [{:url "https://clojure.org/reference/transducers" :title "Clojure - Transducers"}
                                                {:url "https://stub.invalid/only-here" :title "stub"}]}}))
  (let [port (ts/atom-port (bt/make-null-searcher))
        a (doto (sut/make-addon) (addon/initialize! (cond-> {:search/port port}
                                                      (System/getenv "HIVE_WEB_SEARCH_VENV")
                                                      (assoc :ddg/venv (System/getenv "HIVE_WEB_SEARCH_VENV")))))
        py ((get (addon/hooks a) :web-search/probe-python!))
        res (bt/-search ((:get port)) nil "clojure transducers" {:params {"query" "clojure transducers"}})
        ok (:ok res)]
    (println "python:" py)
    (println "answered:" (:answered ok) "count:" (:count ok))
    (println "failed:" (:failed ok))
    (println "multi-provider hits:" (count (filter #(< 1 (count (:providers %))) (:results ok))))
    (is (= :ready (:python/state py)))
    (is (some #{"stub-upstream"} (:answered ok)))
    (is (some #(re-find #"^ddg" %) (concat (:answered ok) (map :provider (:failed ok)))))
    (addon/shutdown! a)
    (extension/deregister! "stub-upstream")))
