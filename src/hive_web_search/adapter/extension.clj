(ns hive-web-search.adapter.extension
  "Stratum 7, adapter: providers other addons register, as SearchProviders.

   THE EXTERNAL PROVIDER CONTRACT (owned and documented by this library; the
   registry itself is hive-addon's `hive-addon.registry.extension`):

     key    :web-search.provider/<id>        (<id> is the ProviderId)
     value  (fn [request] result)
     request {:query \"...\" :max-results 10 :region \"wt-wt\"
              :time-range nil|\"day\"|\"week\"|\"month\"|\"year\"
              :allowed-domains [..] :blocked-domains [..]
              :params {<the caller's raw `web search` params>}}
     result {:ok {:hits [{:url :title :snippet} ..] :warnings [..]}}
            | {:error <keyword> :message \"one line\"}

   Plain data with unqualified keys: a provider depends on hive-addon only,
   never on this library, and keeps reading its own params out of :params.
   The fn may throw or hang: the adapter answers a throw as an Err and the
   pipeline bounds the wait.

   Registered providers are read on EVERY search (`registered`), so an addon
   mounted, reloaded or ejected after this one is picked up or dropped with
   no ordering between the two."
  (:require [hive-addon.registry.extension :as ext]
            [hive-web-search.port :as port]
            [hive-web-search.promote.answer :as answer]
            [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def key-ns "web-search.provider")

(defn provider-key
  "The registry key of provider ID."
  [id]
  (keyword key-ns id))

(m/=> provider-key [:=> [:cat s/ProviderId] :keyword])

(defn request
  "The plain-data request QUERY makes of an external provider."
  [{:query/keys [text max-results region time-range allowed-domains blocked-domains params]}]
  {:query text :max-results max-results :region region :time-range time-range
   :allowed-domains allowed-domains :blocked-domains blocked-domains
   :params (or params {})})

(m/=> request [:=> [:cat s/Query] s/ExtRequest])

(defrecord ExtensionProvider [id f]
  port/SearchProvider
  (-provider-id [_] id)
  (-search [_ query]
    (answer/ext->answer id (f (request query)))))

(defn provider
  "The SearchProvider of external fn F registered as ID."
  [id f]
  (->ExtensionProvider id f))

(m/=> provider [:=> [:cat s/ProviderId ifn?] port/Provider])

(defn registered-ids
  "The ids of every provider registered under :web-search.provider/*, sorted."
  []
  (->> (ext/registered-keys)
       (filter #(= key-ns (namespace %)))
       (map name)
       sort
       vec))

(m/=> registered-ids [:=> [:cat] [:vector s/ProviderId]])

(defn registered
  "SearchProviders for every external provider registered right now."
  []
  (into [] (keep (fn [id] (when-let [f (ext/get-extension (provider-key id))] (provider id f))))
        (registered-ids)))

(m/=> registered [:=> [:cat] [:vector port/Provider]])

(defn register!
  "Register F as external provider ID (what a provider addon calls)."
  [id f]
  (ext/register! (provider-key id) f))

(m/=> register! [:=> [:cat s/ProviderId ifn?] :keyword])

(defn deregister!
  [id]
  (ext/deregister! (provider-key id)))

(m/=> deregister! [:=> [:cat s/ProviderId] :keyword])
