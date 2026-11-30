(ns hive-web-search.web
  "Stratum 8, facade: the composite as an MCP `web search` handler, offered
   to the addon that contributes `web search` (hive-ingestor-firecrawl)
   through hive-addon's registry.extension under `handler-key`.

   Why: hive-mcp routes `web search` to an addon's contributed command when
   there is one, and to basic-tools-mcp's IWebSearcher (filled by this
   addon) only when there is none. The contributing addon looks this key up
   on every call and, when present, answers through it, so `web search`
   reaches the composite whichever of the two addons is mounted first and
   neither depends on the other's code. Absent, it answers alone, as
   before.

   The handler answers the same JSON text the contributed command did,
   plus per-result :providers and the :answered/:failed lists."
  (:require [basic-tools-mcp.web.search :as bt]
            [clojure.data.json :as json]
            [hive-addon.registry.extension :as ext]
            [hive-dsl.result :as r]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def handler-key
  "registry.extension key of the composite `web search` handler:
   (fn [params] mcp-response)."
  :web-search/search)

(def McpResponse
  [:map [:content [:vector [:map [:type :string] [:text :string]]]] [:isError {:optional true} :boolean]])

(defn- param [params k]
  (get params k (get params (keyword k))))

(defn response
  "The MCP response for RESULT, the composite's Result."
  [result]
  (if (r/ok? result)
    {:content [{:type "text" :text (json/write-str (:ok result) :escape-slash false)}]}
    {:isError true :content [{:type "text" :text (str (or (:message result) (:error result)))}]}))

(m/=> response [:=> [:cat :map] McpResponse])

(defn handler
  "A `web search` handler over SEARCHER (an IWebSearcher), reading the
   caller's raw PARAMS; the emitter is not involved (the host's streaming
   sink belongs to the core path)."
  [searcher]
  (fn [params]
    (let [params (or params {})]
      (response (bt/-search searcher (bt/make-noop-emitter) (param params "query") {:params params})))))

(m/=> handler [:=> [:cat [:fn #(satisfies? bt/IWebSearcher %)]] ifn?])

(defn offer!
  "Register the handler over SEARCHER under `handler-key`."
  [searcher]
  (ext/register! handler-key (handler searcher)))

(m/=> offer! [:=> [:cat [:fn #(satisfies? bt/IWebSearcher %)]] :keyword])

(defn withdraw!
  []
  (ext/deregister! handler-key)
  nil)

(m/=> withdraw! [:=> [:cat] :nil])
