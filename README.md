# hive-web-search

One `web search` over several search engines. The answer merges them,
de-duplicates by URL, ranks pages several engines agree on first, and says
per result which providers returned it, plus which providers answered and
which failed and why.

It is an IAddon (`hive.web-search`) that fills a port it does not own:
[basic-tools-mcp](https://github.com/hive-agi/basic-tools-mcp)'s
`basic-tools-mcp.web.search/IWebSearcher`, installed with
`basic-tools-mcp.web.api/set-default-searcher!`. basic-tools-mcp stays
JVM-only; everything Python lives here.

## Providers

| id | what | how |
|---|---|---|
| `ddg-html` | DuckDuckGo's HTML results page | one form POST per query through curl_cffi impersonating a browser (DuckDuckGo rejects by TLS fingerprint), parsed in Clojure with jsoup |
| `ddgs:<backend>` | one backend of the [ddgs](https://pypi.org/project/ddgs/) library | `yahoo` by default; `brave`, `duckduckgo`, `grokipedia`, `mojeek`, `startpage`, `wikipedia` accepted |
| any `<id>` another addon registers | e.g. `firecrawl` from hive-ingestor-firecrawl | see "External providers" |

Every provider is asked in parallel, each bounded by `:search/timeout-ms`.
A provider that fails, times out or throws never fails the search; it is
listed under `failed`. Only when every provider failed is the answer an
error, whose text names each failure.

### Ranking

1. agreement: how many providers returned the page. A page two engines
   agree on outranks any page only one returned, whatever rank that one
   engine gave it;
2. reciprocal-rank fusion (sum of 1/(60 + rank)) among pages with equal
   agreement;
3. best rank, then first appearance, so the order is total.

URLs are compared by identity: http/https, `www.`, default port, trailing
slash, fragment and tracking params (`utm_*`, `fbclid`, ...) do not make a
second result. `allowed_domains` / `blocked_domains` are applied after the
merge, so they hold for every provider.

### Answer

```clojure
{:query "clojure transducers" :provider "composite" :count 9
 :results [{:title "..." :url "https://clojure.org/reference/transducers" :snippet "..."
            :position 1 :providers ["firecrawl" "ddgs:yahoo"]} ...]
 :answered ["firecrawl" "ddgs:yahoo"]
 :failed [{:provider "ddg-html" :reason "ddg/challenged"
           :message "DuckDuckGo answered its bot challenge (HTTP 202) with profiles firefox, chrome"}]}
```

## External providers

An addon becomes a provider without depending on this library. The port is
hive-addon's opaque registry, `hive-addon.registry.extension`, and the
contract is plain data:

```clojure
(hive-addon.registry.extension/register!
  :web-search.provider/<id>
  (fn [{:keys [query max-results region time-range allowed-domains blocked-domains params]}]
    ;; params: the caller's raw `web search` params, so the provider reads
    ;; its own (categories, scrape_results, ...) without the core knowing them
    {:ok {:hits [{:url "..." :title "..." :snippet "..."}] :warnings ["..."]}}
    ;; or {:error :some/reason :message "one line"}
    ))
```

Registered providers are read on every search, so an addon mounted,
reloaded or ejected after this one is picked up or dropped with no
ordering. Unregister with `deregister!` on shutdown.

This addon in turn offers the composite as a `web search` handler under
`:web-search/search` (`(fn [params] mcp-response)`). An addon that
contributes the `web search` command itself (the host routes to it rather
than to the core searcher) answers through that handler when it is present,
so the host's route reaches the composite either way.

## Params

`query`, `max_results` (1-25, default 10), `allowed_domains`,
`blocked_domains` (lists, or text: a JSON array, comma/space separated, one
value), `time_range` (`day` `week` `month` `year`), `country` + `lang`
(two-letter codes; DuckDuckGo region `<country>-<lang>`). Every other param
reaches external providers untouched under `:params`.

## Install

1. Put the library on the host classpath (`:local/root` or the jar).
2. Build a venv for **the same Python minor version as the libpython the
   host JVM loads**. A JVM holds one CPython for every addon; a venv built
   for another version imports abi3 wheels fine and then fails on compiled
   ones (`cannot import name 'etree' from 'lxml'`). Read the running
   version first (in a running JVM, the `libpython3.X.so` in
   `/proc/<pid>/maps`), then:

   ```sh
   PY=3.X   # the minor version the host JVM runs
   uv venv --python "$PY" ~/.local/share/hive-web-search/venv
   uv pip install --python ~/.local/share/hive-web-search/venv/bin/python \
     -r python/requirements.txt
   ```

CPython is embedded through libpython-clj (no sidecar) and started on the
first DuckDuckGo search, never at mount. If another addon already started
it, it is reused: only the venv's site-packages is appended to `sys.path`.
Every Python call runs on one thread (`hive-web-search-python`) under
`with-gil`, bounded by the timeout.

## Config

`:addons {"hive.web-search" {...}}`, defaults shown:

| key | default | meaning |
|---|---|---|
| `:search/providers` | `["ddg-html" "ddgs:yahoo"]` | built-in providers |
| `:search/timeout-ms` | `20000` | bound on every provider for one search |
| `:ddg/venv` | `~/.local/share/hive-web-search/venv` | venv whose matching `lib/pythonX.Y/site-packages` is used |
| `:ddg/python` | `<venv>/bin/python` | interpreter to start if none is running yet |
| `:ddg/impersonate` | `["firefox" "chrome" "safari"]` | curl_cffi profiles: the first for every request, the next for the one retry after a challenge |
| `:ddg/request-timeout-s` | `15` | one HTTP request |
| `:ddg/min-gap-ms` / `:ddg/max-wait-ms` | `2000` / `4000` | at least 2 s between requests to one site; a request skips instead of waiting longer |
| `:ddg/cooldown-steps-ms` | `[30000 120000 600000]` | after consecutive challenges skip the site 30 s, 2 min, then 10 min (the last step repeats); any other answer resets |

## Health

`:ok` when the composite is the installed searcher and nothing is wrong.
`:degraded`, with the reason under `:problems`, when another searcher
replaced it, Python or `curl_cffi`/`ddgs` is missing, **the venv was built
for another Python version** (the message names both versions and the
rebuild command; nothing of that venv is imported), DuckDuckGo is cooling
down, or a configured provider id is unknown. Details list built-in and
external providers, the interpreter, cooldowns and search counts. The hook
`:web-search/probe-python!` starts Python on request.

## Limits

- DuckDuckGo challenges per request, intermittently (HTTP 202 and an
  anomaly page). A challenge is retried once with the next profile, then
  the site cools down. Changing exit IP does not help.
- `ddgs` backends other than `yahoo` often answer "No results found";
  single engines are intermittent upstream.
- `time_range`/`country` are honoured by DuckDuckGo and ddgs; external
  providers decide for themselves.
- The host's streaming emitter receives every hit and the final result;
  an emitter that throws is caught and counted (`:emitter-failures`), it
  never fails a search.

## Roll back

Unmount the addon (`hot eject addon=hive.web-search`, or remove it from the
host's deps). Shutdown puts back the searcher that was installed before it
(unless something replaced the composite since, which is left alone) and
withdraws the `:web-search/search` handler, so `web search` answers exactly
as before. External providers stay registered and harmless. The venv can
be deleted.

## Develop

```sh
clojure -M:test          # unit suite, live test skipped
clojure -M:test:live     # opt-in: real DuckDuckGo through the composite
```

Strata, bottom up: `schema` (malli value objects) → `port` → `collect` →
`promote.*` (pure: URL identity, HTML parse, answers, merge and rank,
politeness, venv choice) → `pipeline` (fan-out, politeness decorator) →
`boundary.*` (the only Python and network code) → `adapter.*` → `searcher`,
`web`, `addon`. Every public function carries an `m/=>` contract; tests use
stubs passed in, never `with-redefs`.

## License

MIT, see [LICENSE](LICENSE).
