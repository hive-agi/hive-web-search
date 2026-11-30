(ns hive-web-search.promote.venv
  "Stratum 4, promote (pure): which venv site-packages fits the interpreter.

   The host JVM holds ONE CPython for every addon. A venv built for another
   minor version imports abi3 wheels (curl_cffi) fine and then fails on a
   compiled one (lxml: `cannot import name 'etree'`), so a mismatch must be
   caught BEFORE anything of the venv is put on sys.path: a failed
   half-import stays cached in sys.modules for the life of the JVM.

   Decided from data only: the running interpreter's version text and the
   names of the venv's lib/pythonX.Y directories that hold a site-packages."
  (:require [clojure.string :as str]
            [hive-web-search.schema :as s]
            [malli.core :as m]))

;; SPDX-License-Identifier: MIT

(defn minor-version
  "The X.Y of a sys.version text (\"3.14.0 (main, ...)\"), or nil."
  [version-text]
  (some->> (str version-text) (re-find #"^\s*(\d+)\.(\d+)") rest (str/join ".")))

(m/=> minor-version [:=> [:cat [:maybe :string]] [:maybe s/PyVersion]])

(defn lib-version
  "The X.Y of a venv lib directory name (\"python3.12\"), or nil."
  [dir-name]
  (some->> (str dir-name) (re-matches #"python(\d+\.\d+)") second))

(m/=> lib-version [:=> [:cat :string] [:maybe s/PyVersion]])

(defn install-command
  "The install command for VENV built for Python VERSION (X.Y). VERSION nil
   derives it at install time from the python3 on PATH, which must be the
   one whose libpython the host JVM loads."
  [venv version]
  (let [py (str venv "/bin/python")
        v (or version "$(python3 -c 'import sys; print(\"%d.%d\" % sys.version_info[:2])')")]
    (str "uv venv --python " v " " venv " && uv pip install --python " py
         " -r python/requirements.txt")))

(m/=> install-command [:=> [:cat :string [:maybe s/PyVersion]] :string])

(defn choose
  "The VenvVerdict for the running interpreter's VERSION-TEXT, the VENV path
   and LIB-DIRS, {dir-name site-packages-path} of the venv's lib/pythonX.Y
   directories that hold a site-packages."
  [version-text venv lib-dirs]
  (let [running (minor-version version-text)
        offered (into {} (keep (fn [[d sp]] (when-let [v (lib-version d)] [v sp]))) lib-dirs)]
    (cond
      (empty? offered)
      {:error :python/venv-missing
       :message (str "no lib/pythonX.Y/site-packages under " venv
                     ". Install: " (install-command venv running))}

      (contains? offered running)
      {:ok {:site-packages (offered running) :version running}}

      :else
      {:error :python/venv-mismatch
       :message (str "the venv " venv " is built for Python " (str/join ", " (sort (keys offered)))
                     " but the interpreter running in this JVM is " (or running "unknown")
                     "; compiled wheels would not import. Rebuild it: "
                     (install-command venv running))})))

(m/=> choose [:=> [:cat [:maybe :string] :string [:map-of :string :string]] s/VenvVerdict])
