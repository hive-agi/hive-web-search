(ns hive-web-search.port
  "Stratum 2, ports. The two seams of this library:

   SearchProvider  one search backend: DuckDuckGo's HTML page, a ddgs
                   backend, or an external provider an addon registered
                   (adapter.extension). Answers a hive-dsl Result of a
                   ProviderAnswer and never throws.
   PythonGateway   the ONLY seam to CPython. A provider that does not touch
                   Python never sees it; a test hands in a stub.

   The port this library FILLS is basic-tools-mcp's IWebSearcher
   (searcher.clj); the port external providers register under is
   hive-addon's registry.extension (adapter.extension). Neither is defined
   here.

   The protocol methods are the implementors' side. Callers go through the
   contracted functions below, so every crossing is checked by its schema
   when instrumented."
  (:require [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(defprotocol SearchProvider
  (-provider-id [this] "The ProviderId this provider reports.")
  (-search [this query] "Result of a ProviderAnswer for QUERY. Never throws."))

(defprotocol PythonGateway
  (-status [this] "PythonStatus, read without starting the interpreter.")
  (-post-form [this request] "Result of an HttpResponse for a FormRequest.")
  (-ddgs-text [this request] "Result of [DdgsRow] for a DdgsRequest."))

(def Provider [:fn {:error/message "must satisfy SearchProvider"} #(satisfies? SearchProvider %)])
(def Gateway [:fn {:error/message "must satisfy PythonGateway"} #(satisfies? PythonGateway %)])

(defn provider-id
  [provider]
  (-provider-id provider))

(m/=> provider-id [:=> [:cat Provider] s/ProviderId])

(defn- thrown [provider t]
  {:error :provider/threw
   :message (str (try (-provider-id provider) (catch Throwable _ "provider"))
                 " threw " (.getSimpleName (class t)) ": " (ex-message t))})

(defn search
  "Run QUERY on PROVIDER. A provider that breaks its contract by throwing is
   answered as an Err here, so nothing crosses the port as an exception."
  [provider query]
  (try (-search provider query)
       (catch Throwable t (thrown provider t))))

(m/=> search [:=> [:cat Provider s/Query] s/AnswerResult])

(defn status
  [gateway]
  (-status gateway))

(m/=> status [:=> [:cat Gateway] s/PythonStatus])

(defn post-form
  [gateway request]
  (-post-form gateway request))

(m/=> post-form [:=> [:cat Gateway s/FormRequest] (s/result-of s/HttpResponse)])

(defn ddgs-text
  [gateway request]
  (-ddgs-text gateway request))

(m/=> ddgs-text [:=> [:cat Gateway s/DdgsRequest] (s/result-of [:vector s/DdgsRow])])
