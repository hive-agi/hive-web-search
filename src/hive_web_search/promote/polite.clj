(ns hive-web-search.promote.polite
  "Stratum 4, promote (pure): the politeness decisions toward one site.

   One request per query page, at least :ddg/min-gap-ms between two
   requests to the same site, and after an answer whose :error is in
   :ddg/cooldown-reasons (the challenge) a cooldown during which the
   provider is SKIPPED instead of asked again.

   The challenge is intermittent per request (measured: the same exit and
   profile answer 200, then 202, then 200), so the cooldown GROWS with
   consecutive challenges instead of being one long flat pause:
   :ddg/cooldown-steps-ms, by default 30 s, 2 min, 10 min, the last step
   repeating. Any answer that is not a challenge resets the count.

   The impersonation profile for a retry is decided here too
   (`retry-profile`). The state is a PoliteState; the clock is a number
   handed in, so this is testable as plain data. The decorator that holds
   the state is pipeline/polite."
  (:require [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(def Policy
  [:map [:ddg/min-gap-ms :int] [:ddg/max-wait-ms :int]
   [:ddg/cooldown-steps-ms [:vector {:min 1} :int]] [:ddg/cooldown-reasons [:set :keyword]]])

(defn admit
  "Whether a request may go out at NOW-MS: :go, :wait (sleep :wait-ms
   first, within the policy's max wait) or :skip (with :reason)."
  [{:ddg/keys [min-gap-ms max-wait-ms]} {:keys [last-request-ms cooldown-until-ms cooldown-reason]} now-ms]
  (cond
    (and cooldown-until-ms (< now-ms cooldown-until-ms))
    {:decision :skip :reason :provider/cooling-down
     :message (str "skipped: cooling down for " (quot (- cooldown-until-ms now-ms) 1000)
                   " s more after " (some-> cooldown-reason name))}

    (and last-request-ms (< (- now-ms last-request-ms) min-gap-ms))
    (let [wait (- min-gap-ms (- now-ms last-request-ms))]
      (if (<= wait max-wait-ms)
        {:decision :wait :wait-ms wait}
        {:decision :skip :reason :provider/rate-limited
         :message (str "skipped: next request allowed in " wait " ms")}))

    :else {:decision :go}))

(m/=> admit [:=> [:cat Policy s/PoliteState :int] s/Admission])

(defn sent
  "STATE after a request went out at NOW-MS."
  [state now-ms]
  (assoc state :last-request-ms now-ms))

(m/=> sent [:=> [:cat s/PoliteState :int] s/PoliteState])

(defn cooldown-ms
  "The cooldown after the STRIKES-th consecutive challenge (1-based): the
   STRIKES-th step, the last one repeating."
  [steps strikes]
  (nth steps (min (dec (count steps)) (max 0 (dec strikes)))))

(m/=> cooldown-ms [:=> [:cat [:vector {:min 1} :int] :int] :int])

(defn answered
  "STATE after the provider answered RESULT at NOW-MS: a challenge adds a
   strike and starts the cooldown of that strike; anything else clears the
   strikes."
  [{:ddg/keys [cooldown-steps-ms cooldown-reasons]} state result now-ms]
  (if (contains? cooldown-reasons (:error result))
    (let [strikes (inc (or (:strikes state) 0))]
      (assoc state :strikes strikes
             :cooldown-until-ms (+ now-ms (cooldown-ms cooldown-steps-ms strikes))
             :cooldown-reason (:error result)))
    (assoc state :strikes 0)))

(m/=> answered [:=> [:cat Policy s/PoliteState :map :int] s/PoliteState])

(defn retry-profile
  "The impersonation profile to retry with after TRIED (the profiles already
   used for this query) were challenged: the first of PROFILES not tried,
   or nil when a retry was already spent (one retry per query)."
  [profiles tried]
  (when (< (count tried) 2)
    (first (remove (set tried) profiles))))

(m/=> retry-profile [:=> [:cat [:vector s/Profile] [:vector s/Profile]] [:maybe s/Profile]])
