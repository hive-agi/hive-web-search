(ns hive-web-search.hardening-test
  "The hardening of the DuckDuckGo path: venv version matching, one retry
   with another impersonation profile, and the growing cooldown."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-web-search.adapter.ddg-html :as ddg-html]
            [hive-web-search.pipeline :as pipeline]
            [hive-web-search.port :as port]
            [hive-web-search.promote.polite :as polite]
            [hive-web-search.promote.venv :as venv]
            [hive-web-search.schema :as s]
            [hive-web-search.test-support :as ts]
            [malli.core :as m]))

(deftest venv-must-match-the-running-interpreter
  (let [dirs {"python3.12" "/v/lib/python3.12/site-packages" "python3.14" "/v/lib/python3.14/site-packages"}]
    (testing "the site-packages of the running minor version is chosen"
      (is (= {:ok {:site-packages "/v/lib/python3.14/site-packages" :version "3.14"}}
             (venv/choose "3.14.0 (main, Oct  7 2025) [GCC 15.2.0]" "/v" dirs))))
    (testing "a venv built only for another version is a mismatch, and names the rebuild"
      (let [v (venv/choose "3.14.0 (main)" "/v" {"python3.12" "/v/lib/python3.12/site-packages"})]
        (is (m/validate s/VenvVerdict v))
        (is (= :python/venv-mismatch (:error v)))
        (is (re-find #"built for Python 3\.12" (:message v)))
        (is (re-find #"interpreter running in this JVM is 3\.14" (:message v)))
        (is (re-find #"uv venv --python 3\.14 /v" (:message v)))))
    (testing "no venv at all"
      (is (= :python/venv-missing (:error (venv/choose "3.14.0" "/v" {})))))
    (testing "the documented install command never hard-codes a version"
      (is (not (re-find #"3\.1\d" (venv/install-command "/v" nil))))
      (is (re-find #"sys.version_info" (venv/install-command "/v" nil))))
    (is (= "3.14" (venv/minor-version "3.14.0 (main)")))
    (is (= "3.12" (venv/lib-version "python3.12")))
    (is (nil? (venv/lib-version "site-packages")))))

(deftest a-challenge-is-retried-once-with-another-profile
  (testing "challenged, then answered: one search, two requests, results"
    (let [answers (atom [{:ok {:status 202 :body (ts/fixture "anomaly.html")}}
                         {:ok {:status 200 :body (ts/fixture "results.html")}}])
          gw (ts/stub-gateway {:post (fn [_] (let [a (first @answers)] (swap! answers rest) a))})
          res (port/search (ddg-html/provider gw ["firefox" "chrome" "safari"]) (ts/query))]
      (is (= 3 (count (get-in res [:ok :answer/hits]))))
      (is (= ["firefox" "chrome"] (mapv (comp :impersonate second) @(:calls gw))))))
  (testing "challenged twice: the challenge is reported after exactly one retry"
    (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 202 :body ""}})})
          res (port/search (ddg-html/provider gw ["firefox" "chrome" "safari"]) (ts/query))]
      (is (= :ddg/challenged (:error res)))
      (is (re-find #"firefox, chrome" (:message res)))
      (is (= 2 (count @(:calls gw))))))
  (testing "any other failure is not retried"
    (let [gw (ts/stub-gateway {:post (constantly {:ok {:status 500 :body ""}})})]
      (is (= :ddg/http-status (:error (port/search (ddg-html/provider gw ["firefox" "chrome"]) (ts/query)))))
      (is (= 1 (count @(:calls gw))))))
  (testing "one profile only: no retry"
    (is (nil? (polite/retry-profile ["firefox"] ["firefox"])))))

(def policy {:ddg/min-gap-ms 0 :ddg/max-wait-ms 0 :ddg/cooldown-steps-ms [30000 120000 600000]
             :ddg/cooldown-reasons #{:ddg/challenged}})

(deftest the-cooldown-grows-with-consecutive-challenges-and-resets
  (let [st (fn [s n] (polite/answered policy s {:error :ddg/challenged} n))]
    (is (= 30000 (:cooldown-until-ms (st {} 0))))
    (is (= (+ 1000 120000) (:cooldown-until-ms (st (st {} 0) 1000))))
    (is (= (+ 2000 600000) (:cooldown-until-ms (st (st (st {} 0) 1000) 2000))))
    (is (= (+ 3000 600000) (:cooldown-until-ms (st (st (st (st {} 0) 1000) 2000) 3000))) "the last step repeats")
    (is (= 0 (:strikes (polite/answered policy (st {} 0) {:ok {}} 50000))) "an answer resets the strikes")
    (is (= 30000 (polite/cooldown-ms [30000 120000 600000] 1)))))

(deftest politeness-through-the-decorator
  (let [now (atom 0)
        slept (atom [])
        policy {:ddg/min-gap-ms 2000 :ddg/max-wait-ms 4000 :ddg/cooldown-steps-ms [30000 120000]
                :ddg/cooldown-reasons #{:ddg/challenged}}
        answers (atom [{:ok {:answer/provider "p" :answer/hits []}}
                       {:error :ddg/challenged :message "202"}])
        inner (ts/stub-provider "p" (fn [_] (let [a (first @answers)] (swap! answers rest) a)))
        p (pipeline/polite inner policy (atom {}) #(deref now) #(do (swap! slept conj %) (swap! now + %)))]
    (is (contains? (port/search p (ts/query)) :ok))
    (swap! now + 500)
    (testing "the second request waits out the gap"
      (is (= :ddg/challenged (:error (port/search p (ts/query)))))
      (is (= [1500] @slept)))
    (testing "after a challenge the provider is skipped for 30 s, not 10 min"
      (swap! now + 1000)
      (is (= :provider/cooling-down (:error (port/search p (ts/query)))))
      (is (= 2 (count @(:calls inner))))
      (swap! now + 30000)
      (reset! answers [{:ok {:answer/provider "p" :answer/hits []}}])
      (is (contains? (port/search p (ts/query)) :ok)))))
