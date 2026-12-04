(ns com.adgoji.vistarmedia
  (:require
   [camel-snake-kebab.core :as csk]
   [clojure.data.json :as json]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [hato.client :as hc]
   [hato.middleware :as hmw])
  (:import java.net.http.HttpClient
           java.util.concurrent.ExecutorService
           java.util.concurrent.Executors))

(def ^:private default-base-url "https://platform-api.vistarmedia.com/api")
(def ^:private default-reporting-url "https://trafficking.vistarmedia.com")
(def ^:private session-path "/session")

(defn- decode-json
  [body charset]
  (with-open [reader (io/reader body :encoding charset)]
    (json/read reader
               {:key-fn     csk/->kebab-case-keyword
                :eof-error? false
                :eof-value  nil})))

(defn- json-response?
  [resp]
  (some-> resp
          :content-type
          (name)
          (str/includes? "json")))

(defn- coerce-json-body
  "Custom JSON coercer for hato that uses data.json."
  [_req resp]
  (let [^String charset (or (-> resp :content-type-params :charset) "UTF-8")]
    (if (json-response? resp)
      (update resp :body decode-json charset)
      (update resp :body #(some-> % (slurp :encoding charset))))))

(defmethod hmw/coerce-response-body ::json
  [req resp]
  (coerce-json-body req resp))

(defn- encode-json
  [body]
  (when body
    (json/write-str body {:key-fn csk/->snake_case_string})))

(defn- wrap-json-request
  [client]
  (fn
    ([req]
     (client (update req :body encode-json)))
    ([req respond raise]
     (client (update req :body encode-json)
             respond
             raise))))

(def default-middleware
  (conj hmw/default-middleware wrap-json-request))

(defn new-client
  "Returns new VistarMedia DSP API client.

  The only mandatory parameter is `credential` which is a map with
  `:email` and `:password` keys.  The user must have API access.

  Optional parameters:

  - `base-url` - base URL of the DSP API, in case you want to
    override it and use another environment.  Defaults to
    `https://platform-api.vistarmedia.com/api`.
  - `reporting-url` - base URL of the DSP Reporting API, which lives
    on a separate host.  Override it to use another environment (e.g.
    staging).  Defaults to `https://trafficking.vistarmedia.com`.
  - `http-opts` - overrides for the internal hato HTTP client.  The
    options are merged with the default options map, but
    `:cookie-policy` is always set to `:all` (it's necessary for
    authentication to work).
  - `wrap-request` - a function `(fn [thunk] ...)` that wraps every
    HTTP call made by the client, including login calls.  Useful to
    set up retry or rate limiter policies.  `thunk` takes no args and
    returns the full hato response map (status, headers, decoded
    body).  Status checks happen after the wrapper returns, so the
    wrapper also sees error responses.

    The thunk's metadata describes the request:

    - `::op` - the operation keyword from [ops], or `::login` for the
      authentication call;
    - `::method` - HTTP method keyword, e.g. `:get`;
    - `::path` - request path with path parameters substituted, e.g.
      `/dsp/v1/advertisers/123`;
    - `::url-key` - client key of the base URL the path is appended
      to: `::base-url` or `::reporting-url`;
    - `::wrap-opts` - the `::wrap-opts` value passed to [invoke], as
      given; also set on the re-login that the call triggers.  The
      library never reads it.  Absent when not provided.

    The metadata never includes the request payload or credentials.
    Read it from the thunk the wrapper receives: wrapping the thunk in
    another fn (e.g. when composing wrappers) drops it."
  [{::keys [credential http-opts base-url reporting-url wrap-request]}]
  (when-not credential
    (throw (IllegalArgumentException/new (format "Missing required key: %s" ::credential))))
  (let [executor (when-not (:executor http-opts)
                   (Executors/newVirtualThreadPerTaskExecutor))
        client   (hc/build-http-client
                  (-> {:connect-timeout 10000
                       :redirect-policy :always
                       :version         :http-2
                       :cookie-policy   :all}
                      (into (dissoc http-opts :cookie-policy))
                      (cond-> executor (assoc :executor executor))))]
    {::credential    credential
     ::http-client   client
     ::base-url      (or base-url default-base-url)
     ::reporting-url (or reporting-url default-reporting-url)
     ::wrap-request  wrap-request
     ::executor      executor}))

(defn close-client
  "Close the internal HTTP connection pool and executor.

  NOTE: if custom executor was provided during client initialization,
  it won't be closed."
  [{::keys [http-client executor]}]
  (HttpClient/.close http-client)
  (when executor
    (ExecutorService/.close executor)))

(defn- request
  [{::keys [http-client wrap-request] :as client}
   {::keys [method path url-key params] :as req}]
  (let [url-key* (or url-key ::base-url)
        url      (get client url-key*)
        ctx      (-> req
                     (dissoc ::params)
                     (assoc ::url-key url-key*))
        call     (with-meta
                   (fn request-call
                     []
                     (hc/request (cond-> {:method            method
                                          :url               (str url path)
                                          :http-client       http-client
                                          :content-type      :json
                                          :as                ::json
                                          :coerce            :always
                                          :middleware        default-middleware
                                          :throw-exceptions? false}
                                   (:body params)
                                   (assoc :body (:body params))
                                   (:query-params params)
                                   (assoc :query-params (:query-params params)))))
                   ctx)]
    (if wrap-request
      (wrap-request call)
      (call))))

(def ops
  "Map of all supported operations to `[method path]` or
  `[method path url-key]`.

  `url-key` is the client key holding the base URL the path is
  appended to: `::base-url` (DSP API) when omitted, `::reporting-url`
  for the Reporting API operations."
  {::advertisers-list         [:get "/dsp/v1/advertisers"]
   ::advertiser-create        [:post "/dsp/v1/advertisers"]
   ::advertiser-get           [:get "/dsp/v1/advertisers/{id}"]
   ::insertion-orders-list    [:get "/dsp/v1/insertion_orders"]
   ::insertion-orders-update  [:patch "/dsp/v1/insertion_orders"]
   ::insertion-orders-create  [:post "/dsp/v1/insertion_orders"]
   ::insertion-order-get      [:get "/dsp/v1/insertion_orders/{id}"]
   ::insertion-order-update   [:patch "/dsp/v1/insertion_orders/{id}"]
   ::campaigns-list           [:get "/dsp/v1/campaigns"]
   ::campaigns-update         [:patch "/dsp/v1/campaigns"]
   ::campaigns-create         [:post "/dsp/v1/campaigns"]
   ::campaign-get             [:get "/dsp/v1/campaigns/{id}"]
   ::campaign-update          [:patch "/dsp/v1/campaigns/{id}"]
   ::campaign-set-targetings  [:put "/dsp/v1/campaigns/{campaign-id}/targetings"]
   ::campaign-get-targetings  [:get "/dsp/v1/campaigns/{campaign-id}/targetings"]
   ::creatives-list           [:get "/dsp/v1/creatives"]
   ::creatives-update         [:patch "/dsp/v1/creatives"]
   ::creative-get             [:get "/dsp/v1/creatives/{id}"]
   ::creative-update          [:patch "/dsp/v1/creatives/{id}"]
   ::creative-categories-list [:get "/dsp/v1/creative_categories"]
   ::creative-category-get    [:get "/dsp/v1/creative_categories/{id}"]
   ::publishers-list          [:get "/dsp/v1/publishers"]
   ::publisher-get            [:get "/dsp/v1/publishers/{id}"]
   ::venues-list              [:get "/dsp/v1/venues"]
   ::venue-get                [:get "/dsp/v1/venues/{id}"]
   ::venue-types-list         [:get "/dsp/v1/venue_types"]
   ::venue-type-get           [:get "/dsp/v1/venue_types/{id}"]
   ;; Reporting
   ::reports-list             [:get "/reports" ::reporting-url]
   ::report-run               [:post "/report" ::reporting-url]
   ::report-create-and-save   [:post "/reports" ::reporting-url]
   ::report-update-and-save   [:put "/reports" ::reporting-url]})

(defn- login
  [client url-key wrap-opts]
  (let [resp (request client
                      (cond-> {::op      ::login
                               ::method  :post
                               ::path    session-path
                               ::url-key url-key
                               ::params  {:body (::credential client)}}
                        (some? wrap-opts)
                        (assoc ::wrap-opts wrap-opts)))]
    (when (not= 200 (:status resp))
      (throw (ex-info "Authorization failed"
                      {:client :vistarmedia})))))

(defn- check-op-status
  [resp op]
  (if (<= 400 (:status resp))
    (throw (ex-info "Operation failed"
                    {:status (:status resp)
                     :op     op
                     :error  (:body resp)}))
    (:body resp)))

(defn- normalize-path
  [path opts]
  (reduce (fn [s [param param-name]]
            (if-let [param-value (get opts (keyword param-name))]
              (str/replace s param (str param-value))
              (throw (ex-info "Missing parameter"
                              {:param-name param-name}))))
          path
          (re-seq #"\{(.+?)\}" path)))

(defn invoke
  "Invoke the `op` operation and return the response body as Clojure map.

  The request is sent to the base URL selected by the operation's
  `url-key` in [ops]: `::base-url` for DSP API operations,
  `::reporting-url` for Reporting API operations.

  Authentication is handled automatically, if operation itself returns
  403 error, login operation is called on the same host as the
  operation and the requested operation is retried once.  If login
  operation fails, an exception is thrown.

  `payload` can optionally include `:query-params`, `:body` or named
  path parameters.  If requested operation is a `:get` operation, only
  `:query-params` is passed to the request, otherwise, only `:body`.
  If operation's path contains any named parameters, those parameters
  must be present in the `payload` with the same name, for example if
  path is '/advertisers/{id}' then payload must contain `:id` keys
  with a valid advertiser ID.  Inspect the [ops] map to figure out
  operation's method and presence of named path parameters.

  Optionally `wrap-opts` can be provided: any value, passed unchanged
  to the client's wrapper in the thunk's metadata under `::wrap-opts`
  (see [new-client]), both for the operation and for the re-login it
  may trigger.  The library never reads it.  Use it to tell the
  wrapper about the call site, e.g. whether to wait for a rate limit
  permit or fail fast.  After a re-login the operation is sent again
  as a new wrapper call with the same metadata.

  DEPRECATED: the per-call `wrap-request` override.  Pass `wrap-opts`
  and branch on it in the client's wrapper instead.  Until it is
  removed, `wrap-request` replaces the client's wrapper for the
  requested operation only and receives the same thunk with request
  metadata.  It bypasses the client's wrapper (and any rate limiter
  in it) and has no effect on the login call, which always goes
  through the client's wrapper."
  [client {::keys [op payload wrap-request wrap-opts]}]
  (if-let [[method path-raw url-key] (get ops op)]
    (let [cl     (cond-> client
                   wrap-request (assoc ::wrap-request wrap-request))
          path   (normalize-path path-raw payload)
          params (if (= :get method)
                   (select-keys payload [:query-params])
                   (select-keys payload [:body]))
          req    (cond-> {::op      op
                          ::method  method
                          ::path    path
                          ::url-key url-key
                          ::params  params}
                   (some? wrap-opts)
                   (assoc ::wrap-opts wrap-opts))
          resp   (request cl req)]
      (if (= 403 (:status resp))
        ;; Use the original client here.  Redefined wrap-request
        ;; should only affect the requested operation.
        (do (login client url-key wrap-opts)
            (-> (request cl req)
                (check-op-status op)))
        (check-op-status resp op)))
    (throw (ex-info "Unsupported operation"
                    {:client :vistarmedia
                     :op     op}))))
