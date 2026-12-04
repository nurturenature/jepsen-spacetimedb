(ns spacetimedb.workload
  (:require [jepsen
             [generator :as gen]
             [role :as role]
             [tests :as tests]]
            [jepsen.tests.cycle.append :as list-append]
            [spacetimedb
             [client :as stdb-client]
             [role :as stdb-role]]
            [spacetimedb.db
             [spacetimedb :as stdb-node]
             [client-node :as client-node]]))

(def default-workload
  "Default workload for test."
  :list-append)

(defn- list-append-restricted
  "Given opts, returns a list-append test with generators that
   - add `:node` to each op
   - restrict ops to the nodes with a [[spacetimedb.role/client-role]]"
  [opts]
  (letfn [(wrap-generator [gen]
            (->> gen
                 gen/with-node
                 (role/restrict-generator stdb-role/client-role)))]
    (-> opts
        list-append/test
        (update :generator       wrap-generator)
        (update :final-generator wrap-generator))))

(defn list-append
  "A SpacetimeDB workload where all appends/reads to a keyed append only list
   happen in a transaction in a `procedure`."
  [{:keys [client-timeout key-count lazyfs? min-txn-length max-txn-length max-writes-per-key universal-timeout watch-client-node?] :as opts}]
  (assert (and key-count min-txn-length max-txn-length max-writes-per-key)
          (str "opts must specify {key-count min-txn-length max-txn-length max-writes-per-key}: " opts))
  (let [watchdog-timeout (+ 1000 universal-timeout)
        stdb (if lazyfs?
               (stdb-node/lazyfs-stdb)
               (stdb-node/stdb))
        cndb (client-node/client-node)
        cndb (if watch-client-node?
               (client-node/watched-client-node cndb watchdog-timeout)
               cndb)
        roles    (stdb-role/roles-map opts)
        roles-db (stdb-role/roles-based-db stdb cndb)
        timeout-client (stdb-client/timeout-stdb-client client-timeout)]
    (merge
     (list-append-restricted opts)
     {:roles  roles
      :db     roles-db
      :client timeout-client
      :fs->stdb {#{:append}    :procedure
                 #{:r}         :procedure
                 #{:append :r} :procedure}})))

(defn list-append-all-functions
  "A [[list-append]] workload that uses:
   - reducer for all append txns
   - procedure for mixed append/read txns
   - local client cache for all read txns"
  [opts]
  (merge
   (list-append opts)
   {:fs->stdb {#{:append}     :reducer
               #{:r}          :local-cache
               #{:append :r}  :procedure}}))

(defn reducer-localcache-only
  "A [[list-append]] workload that uses:
   - reducer for txns consisting of all appends
   - local client cache for txns consisting of all reads
   - fails mixed append/read txns
   
   Sets txn length to: 1 <= txn-length <= 4
   to avoid failing too many mixed append/read txns."
  [opts]
  (let [opts (-> opts
                 (assoc :min-txn-length 1)
                 (assoc :max-txn-length 4))]
    (merge
     (list-append opts)
     {:fs->stdb  {#{:append}    :reducer
                  #{:r}         :local-cache
                  #{:append :r} :fail}})))

(def workloads
  "A map of workload names to functions
   that take CLI options and return workload maps."
  {:list-append               list-append
   :list-append-all-functions list-append-all-functions
   :reducer-localcache-only   reducer-localcache-only
   :none                      (fn [_opts] tests/noop-test)})