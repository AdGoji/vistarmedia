# VistarMedia API client for Clojure

Clojure client implementation for [VistarMedia DSP
API](https://developers.vistarmedia.com/apis/dsp/get-started),
including the DSP Reporting API.

---
[![Clojars Project](https://img.shields.io/clojars/v/com.adgoji/vistarmedia.svg)](https://clojars.org/com.adgoji/vistarmedia)
[![cljdoc badge](https://cljdoc.org/badge/com.adgoji/vistarmedia)](https://cljdoc.org/d/com.adgoji/vistarmedia)

## Requirements

- Java 25+
- Clojure 1.12.8+

## Quick start

### Include the library to your project

See the [clojars](https://clojars.org/com.adgoji/vistarmedia) page for
the latest version.

### Add require

```clojure
(require '[com.adgoji.vistarmedia :as vistarmedia])
```

### Create a new client

```clojure
(def client
  (vistarmedia/new-client
   {::vistarmedia/credential {:email "your@email.com" :password "your-password"}}))
```

### Explore

The main entry point is `vistarmedia/invoke` function, which takes a
client instance and a parameters map, which should have at least
`::vistarmedia/op` key with a supported operation.

To see the list of available operations, inspect `vistarmedia/ops`
map.

Example:

```clojure
(vistarmedia/invoke (client)
                    {::vistarmedia/op ::vistarmedia/advertiser-get
                     ::vistarmedia/payload
                     {:id "123456"}})
;; => {:id "123456", :name "adgoji"}
```

See also documentation for `vistarmedia/invoke` for additional usage
information.

### Reporting

The DSP Reporting API is served from a separate host
(`https://trafficking.vistarmedia.com` by default).  Reporting
operations are invoked the same way as any other operation, the
client routes them to the reporting host and handles authentication
there:

| Operation                               | Request          |
|-----------------------------------------|------------------|
| `::vistarmedia/reports-list`            | `GET /reports`   |
| `::vistarmedia/report-run`              | `POST /report`   |
| `::vistarmedia/report-create-and-save`  | `POST /reports`  |
| `::vistarmedia/report-update-and-save`  | `PUT /reports`   |

```clojure
(vistarmedia/invoke client
                    {::vistarmedia/op ::vistarmedia/report-run
                     ::vistarmedia/payload
                     {:body {:report-type "exchange"
                             :filters     {:advertiser ["123456"]}
                             :groups      ["date" "campaign"]
                             :metrics     ["impressions" "media_cost"]
                             :local-start "2026-03-22T00:00:00"
                             :local-end   "2026-03-28T23:59:59"
                             :timezone    "Europe/Copenhagen"}}})
```

Body keys are converted to snake_case, but values are sent as is, so
group and metric names must be given in their API form
(e.g. `"media_cost"`).

To use another environment, pass `::vistarmedia/reporting-url` (and
`::vistarmedia/base-url` for the DSP API) to `new-client`:

```clojure
(vistarmedia/new-client
 {::vistarmedia/credential    {:email "your@email.com" :password "your-password"}
  ::vistarmedia/reporting-url "https://staging.vistarmedia.com"})
```

### Wrapping requests

`new-client` accepts an optional `::vistarmedia/wrap-request`
function.  It receives a no-arg `thunk` that performs the HTTP call
and returns the full hato response map (status, headers, decoded
body), before any status checks.  The thunk's metadata describes the
request:

|Key                      |Value                                                    |
|-------------------------|---------------------------------------------------------|
|`::vistarmedia/op`       |operation keyword, or `::vistarmedia/login`              |
|`::vistarmedia/method`   |`:get`, `:post`, `:put`, `:patch`                        |
|`::vistarmedia/path`     |path with parameters filled in                           |
|`::vistarmedia/url-key`  |`::vistarmedia/base-url` or `::vistarmedia/reporting-url`|
|`::vistarmedia/wrap-opts`|value passed to `invoke`, if any (see below)             |

The metadata never includes the payload or credentials.

Example: retry server errors, but only for idempotent `GET` requests:

```clojure
(defn retry-get-5xx
  [thunk]
  (let [{::vistarmedia/keys [method]} (meta thunk)]
    (loop [attempt 1]
      (let [resp (thunk)]
        (if (and (= :get method)
                 (<= 500 (:status resp))
                 (< attempt 3))
          (do (Thread/sleep (* 500 attempt))
              (recur (inc attempt)))
          resp)))))

(def client
  (vistarmedia/new-client
   {::vistarmedia/credential   {:email "your@email.com" :password "your-password"}
    ::vistarmedia/wrap-request retry-get-5xx}))
```

The client's wrapper also wraps login calls (`::vistarmedia/op` is
`::vistarmedia/login`).

#### Per-call options

`invoke` accepts an optional `::vistarmedia/wrap-opts` value.  The
library never reads it: it is added unchanged to the thunk's metadata
for the operation and for the re-login a 403 may trigger, and is
absent when not provided.  Use it to let one client-wide wrapper treat
calls differently, e.g. fail fast when serving an HTTP request but
wait for a permit in a background job:

```clojure
(def permits (java.util.concurrent.Semaphore. 5))

(defn limit-concurrency
  [thunk]
  (let [{::vistarmedia/keys [op wrap-opts]} (meta thunk)
        wait-ms (if (= :http (:profile wrap-opts)) 0 30000)]
    (if (.tryAcquire permits wait-ms java.util.concurrent.TimeUnit/MILLISECONDS)
      (try (thunk)
           (finally (.release permits)))
      (throw (ex-info "No permit available" {:op op})))))

(vistarmedia/invoke client
                    {::vistarmedia/op        ::vistarmedia/advertiser-create
                     ::vistarmedia/payload   {:body {:name "adgoji"}}
                     ::vistarmedia/wrap-opts {:profile :http}})
```

**Deprecated:** passing `::vistarmedia/wrap-request` to `invoke`.  It
replaces the client's wrapper for that operation only (bypassing any
rate limiter in it) and never wraps login.  Use
`::vistarmedia/wrap-opts` instead.

## Design decisions

The library is very minimal and basically a small wrapper on top of
hato HTTP client.  The following features are out of scope:
- request/response validation - it's a caller's responsibility to
  provide valid payloads and validate responses.
- pagination - paginated endpoints include `total-size` key, which can
  be used to calculate total list of pages to provide proper `page`
  query parameter.
- resilience - retries and rate limiting are left to the caller via
  the `wrap-request` option, see [Wrapping requests](#wrapping-requests).

## License

Released under the MIT license: https://opensource.org/license/mit
