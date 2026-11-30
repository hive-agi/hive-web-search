(ns hive-web-search.addon
  "Stratum 9, facade: the IAddon `hive.web-search`.

   Construction is pure. `initialize!` reads settings, builds the built-in
   providers (each behind its politeness decorator) over ONE PythonGateway,
   remembers basic-tools-mcp's current default searcher and installs the
   composite searcher in its place (basic-tools-mcp.web.api
   /set-default-searcher!). `shutdown!` puts the remembered searcher back,
   but only while the composite is still the one installed: a searcher
   someone installed after us is left alone.

   It also offers the composite as a `web search` handler (web/offer!) to
   an addon that contributes `web search` itself, so the host's route
   reaches the composite whichever path it takes; shutdown withdraws it.

   Python is NOT started here: the first DuckDuckGo search starts it.
   `health` is honest: :degraded with the reason and the install command
   when Python, curl_cffi or ddgs is missing or the venv was built for
   another Python version, and while DuckDuckGo is cooling down.

   Seams for tests and hosts: :ddg/gateway (a PythonGateway) and
   :search/clock ({:now-ms f :sleep! f}) in the runtime config replace the
   defaults; :search/port ({:get f :set! f}) replaces basic-tools-mcp's
   default-searcher accessors."
  (:require [basic-tools-mcp.web.api :as web-api]
            [clojure.string :as str]
            [hive-addon.protocol :as addon]
            [hive-dsl.result :as r]
            [hive-web-search.adapter.ddg-html :as ddg-html]
            [hive-web-search.adapter.ddgs :as ddgs]
            [hive-web-search.adapter.extension :as extension]
            [hive-web-search.boundary.python :as python]
            [hive-web-search.collect :as collect]
            [hive-web-search.pipeline :as pipeline]
            [hive-web-search.port :as port]
            [hive-web-search.schema :as s]
            [hive-web-search.searcher :as searcher]
            [hive-web-search.web :as web]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def addon-id-value "hive.web-search")

(def default-port
  "basic-tools-mcp's default-searcher accessors, the port this addon fills."
  {:get web-api/default-searcher :set! web-api/set-default-searcher!})

(defn- built-in-provider [settings gateway id]
  (cond
    (= id ddg-html/provider-id) (ddg-html/provider gateway (:ddg/impersonate settings))
    (str/starts-with? id "ddgs:") (let [b (subs id 5)]
                                    (when (contains? ddgs/backends b) (ddgs/provider gateway b)))))

(defn- site-of [id]
  (if (= id ddg-html/provider-id) "duckduckgo" id))

(defn build-providers
  "The polite built-in providers SETTINGS names over GATEWAY. Providers
   hitting the same site share one politeness state. Unknown ids are
   reported, not fatal."
  [settings gateway {:keys [now-ms sleep!]}]
  (let [ids (:search/providers settings)
        states (into {} (map (fn [id] [(site-of id) (atom {})])) ids)
        now-ms (or now-ms #(System/currentTimeMillis))
        sleep! (or sleep! #(Thread/sleep (long %)))]
    {:providers (vec (for [id ids :let [p (built-in-provider settings gateway id)] :when p]
                       (pipeline/polite p settings (states (site-of id)) now-ms sleep!)))
     :states states
     :unknown (vec (remove #(built-in-provider settings gateway %) ids))}))

(m/=> build-providers [:=> [:cat s/Settings port/Gateway [:maybe :map]]
                       [:map [:providers [:vector port/Provider]] [:states :map] [:unknown [:vector :string]]]])

(defn status
  "What this addon knows about itself, as data."
  [{:keys [state]}]
  (let [{:keys [lifecycle settings gateway states unknown errors now-ms composite port]} @state
        now ((or now-ms #(System/currentTimeMillis)))]
    (cond-> {:lifecycle (or lifecycle :new)}
      errors (assoc :errors errors)
      settings (assoc :built-in (:search/providers settings)
                      :external (extension/registered-ids)
                      :installed? (boolean (and composite (identical? composite ((:get port)))))
                      :python (port/status gateway)
                      :cooldowns (into {} (keep (fn [[site st]] (when-let [c (pipeline/cooldown st now)] [site c])))
                                       states))
      composite (assoc :stats (searcher/stats composite))
      (seq unknown) (assoc :unknown-providers unknown))))

(defn health*
  "Health from STATUS: :down unless active; :degraded when the composite is
   no longer the installed searcher, on a missing/mismatched Python, a
   cooldown, or unknown providers."
  [{:keys [lifecycle python cooldowns unknown-providers installed?] :as st}]
  (if (not= :active lifecycle)
    {:status :down :details (select-keys st [:lifecycle :errors])}
    (let [py-state (:python/state python)
          problems (cond-> []
                     (not installed?)
                     (conj "another searcher replaced the composite as basic-tools-mcp's default searcher")
                     (#{:degraded :unavailable} py-state)
                     (conj (str (:python/reason python)
                                (when (seq (:python/missing python))
                                  (str ": " (str/join ", " (:python/missing python))))
                                (when-not (str/includes? (str (:python/reason python)) "Install: ")
                                  (str ". Install: " (:python/install python)))))
                     (seq cooldowns) (conj (str "cooling down: " (pr-str cooldowns)))
                     (seq unknown-providers) (conj (str "unknown providers ignored: " unknown-providers)))]
      {:status (if (seq problems) :degraded :ok)
       :details (cond-> (select-keys st [:built-in :external :installed? :python :cooldowns :stats])
                  (seq problems) (assoc :problems problems)
                  (= :not-started py-state) (assoc :note "Python starts on the first DuckDuckGo search"))})))

(defn- initialize-addon! [{:keys [state seed]} runtime-config]
  (locking state
    (if (= :active (:lifecycle @state))
      {:success? true :already-initialized? true}
      (let [cfg (merge (:addon/config seed) seed (:addon/config runtime-config) runtime-config)
            parsed (collect/settings cfg (System/getProperty "user.home"))]
        (if (r/err? parsed)
          (do (swap! state assoc :lifecycle :error :errors [(:message parsed)])
              {:success? false :errors [(str "invalid hive.web-search config: " (:message parsed))]})
          (let [settings (:ok parsed)
                clock (:search/clock cfg)
                port (or (:search/port cfg) default-port)
                gateway (or (:ddg/gateway cfg) (python/gateway settings))
                {:keys [providers states unknown]} (build-providers settings gateway clock)
                composite (searcher/searcher (constantly providers) (:search/timeout-ms settings))
                previous ((:get port))]
            ((:set! port) composite)
            (web/offer! composite)
            (swap! state assoc :lifecycle :active :settings settings :gateway gateway
                   :owned-gateway? (nil? (:ddg/gateway cfg)) :port port
                   :composite composite :previous previous
                   :states states :unknown unknown :now-ms (:now-ms clock))
            {:success? true :errors []
             :metadata {:built-in (:search/providers settings)
                        :replaced (str (try (.getSimpleName (class previous)) (catch Throwable _ "?")))}}))))))

(defn- shutdown-addon! [{:keys [state]}]
  (locking state
    (let [{:keys [lifecycle port composite previous owned-gateway? gateway]} @state]
      (when (= :active lifecycle)
        (web/withdraw!)
        (when (identical? composite ((:get port)))
          ((:set! port) previous))
        (when owned-gateway? (python/close! gateway))))
    (swap! state #(-> % (dissoc :gateway :states :composite :previous) (assoc :lifecycle :stopped))))
  nil)

(defrecord WebSearchAddon [state seed]
  addon/IAddon
  (addon-id [_] addon-id-value)
  (addon-type [_] :native)
  (capabilities [_] #{:health-reporting})
  (initialize! [this runtime-config] (initialize-addon! this runtime-config))
  (shutdown! [this] (shutdown-addon! this))
  (tools [_] [])
  (schema-extensions [_] {})
  (health [this] (health* (status this)))
  (excluded-tools [_] #{})
  (hooks [this]
    {:web-search/status (fn [] (status this))
     :web-search/probe-python! (fn [] (some-> (:gateway @(:state this)) python/probe!))}))

(defn make-addon
  "Uninitialized IAddon. No thread, interpreter or request."
  ([] (make-addon {}))
  ([seed] (->WebSearchAddon (atom {:lifecycle :new}) (or seed {}))))

(defn addon-ctor
  "hive-addon.mount constructor: config -> uninitialized IAddon."
  [config]
  (make-addon config))
