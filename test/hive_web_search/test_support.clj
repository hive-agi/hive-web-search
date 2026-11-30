(ns hive-web-search.test-support
  "Stubs and recording decorators for the ports. No with-redefs: every
   seam is a constructor argument or a config key."
  (:require [basic-tools-mcp.web.search :as bt]
            [clojure.java.io :as io]
            [hive-web-search.port :as port]))

(defn fixture [name]
  (slurp (io/file "test-resources/fixtures/ddg" name)))

(defrecord StubGateway [status post ddgs calls]
  port/PythonGateway
  (-status [_] status)
  (-post-form [_ req] (swap! calls conj [:post-form req]) (post req))
  (-ddgs-text [_ req] (swap! calls conj [:ddgs-text req]) (ddgs req)))

(defn stub-gateway
  "A PythonGateway answering POST with (POST req) and ddgs with (DDGS req)."
  [{:keys [status post ddgs]}]
  (->StubGateway (or status {:python/state :ready :python/executable "/stub/python" :python/reused? false})
                 (or post (constantly {:error :stub/no-post :message "no post stub"}))
                 (or ddgs (constantly {:error :stub/no-ddgs :message "no ddgs stub"}))
                 (atom [])))

(defrecord StubProvider [id answer calls]
  port/SearchProvider
  (-provider-id [_] id)
  (-search [_ q] (swap! calls conj q) (answer q)))

(defn stub-provider [id answer]
  (->StubProvider id answer (atom [])))

(defn hit [provider position url]
  {:hit/title (str "t " url) :hit/url url :hit/snippet "" :hit/provider provider :hit/position position})

(defn answer [provider & urls]
  {:ok {:answer/provider provider
        :answer/hits (vec (map-indexed (fn [i u] (hit provider (inc i) u)) urls))}})

(defn query
  ([] (query {}))
  ([over]
   (merge {:query/text "clojure transducers" :query/max-results 10 :query/region "wt-wt"
           :query/allowed-domains [] :query/blocked-domains []}
          over)))

(defn recording-emitter
  "An IWebSearchEmitter recording into an atom; THROW? makes every call throw
   (a bus with no handler)."
  [throw?]
  (let [seen (atom [])]
    {:seen seen
     :emitter (reify bt/IWebSearchEmitter
                (-emitter-id [_] :recording)
                (-emit-result! [_ hit]
                  (swap! seen conj [:result hit])
                  (when throw? (throw (ex-info "No handler registered for event: :web-search/result" {}))))
                (-emit-done! [_ s]
                  (swap! seen conj [:done s])
                  (when throw? (throw (ex-info "No handler registered for event: :web-search/done" {})))))}))

(defn atom-port
  "A default-searcher port over an atom holding INITIAL."
  [initial]
  (let [a (atom initial)]
    {:ref a :get (fn [] @a) :set! (fn [s] (reset! a s) s)}))
