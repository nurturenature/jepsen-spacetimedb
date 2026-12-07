(ns spacetimedb.cli
  "Command-line entry point for SpacetimeDB tests."
  (:require [clojure.string :as str]
            [elle.consistency-model :refer [all-anomalies all-models]]
            [jepsen
             [checker :as checker]
             [cli :as cli]
             [generator :as gen]
             [tests :as tests]]
            [jepsen.checker.timeline :as timeline]
            [jepsen.os.debian :as debian]
            [spacetimedb
             [checker :as stdb-checker]
             [nemesis :as nemesis]
             [workload :as workload]]
            [spacetimedb.db
             [client-node :as client-node]
             [spacetimedb :as stdb]]))

(def all-workloads
  "Default collection of workloads for test-all."
  [:list-append])

(def nemeses
  "A collection of valid nemeses."
  #{:clock       ; requires real VMs
    :file-corruption
    :kill-start
    :network
    :partition
    :pause
    :power-glitch})

(def all-nemeses
  "Combinations of nemeses for test-all"
  [[]
   [:kill-start]
   [:network]
   [:partition]
   [:pause]
   [:kill-start :partition]
   [:pause :partition]
   [:kill-start :network]
   [:pause :network]])

(def special-nemeses
  "A map of special nemesis names to collections of faults"
  {:none []
   :all  nemeses})

(defn parse-nemesis-spec
  "Takes a comma-separated nemesis string and returns a collection of keyword
  faults."
  [spec]
  (->> (str/split spec #",")
       (map keyword)
       (mapcat #(get special-nemeses % [%]))))

(defn test-name
  "Given opts, returns a meaningful test name."
  [{:keys [consistency-models concurrency nemesis nodes rate spacetimedb-node time-limit workload] :as _opts}]
  (let [nodes   (into #{} nodes)
        nemesis (into (sorted-set) nemesis)]
    (str (name workload)
         "-" (str/join "," (map name nemesis))
         "-" (->> spacetimedb-node
                  (disj nodes)
                  (count)) "c" ; SpacetimeDB server doesn't count as a client
         "-" (str/join "," (map name consistency-models))
         "-" concurrency "w"
         "-" rate "tps"
         "-" time-limit "s")))

(defn spacetimedb-test
  "Given options from the CLI, constructs a test map."
  [{:keys [check-final-txns? concurrency ignore-logs? lazyfs? nemesis-interval universal-timeout] :as opts}]
  (let [workload-name (:workload opts)
        workload ((workload/workloads workload-name) opts)
        db       (:db workload)
        nemesis  (nemesis/nemesis-package
                  {:db         db
                   :nodes      (:nodes opts)
                   :faults     (:nemesis opts)
                   :clock      {:targets [nil]}
                   :file-corruption {:targets     [[stdb/spacetimedb-host-name]]
                                     :corruptions [{:type :bitflip
                                                    :file stdb/spacetimedb-data-dir
                                                    :probability {:distribution :one-of :values [1e-3 1e-4 1e-5]}}]}
                   :kill-start {:targets [[stdb/spacetimedb-host-name] nil]} ; favor killing the server
                   :network    {:targets   [[stdb/spacetimedb-host-name] :majority] ; favor impacting the server's network
                                :behaviors [{:delay {:time         :1000ms
                                                     :jitter       :100ms
                                                     :correlation  :25%
                                                     :distribution :normal}}]}
                   :partition  {:targets [:primaries]}
                   :pause      {:targets [nil]}
                   :power-glitch {}
                   :interval   nemesis-interval})
        quiesce-timeout (-> universal-timeout (* 4) (quot 1000))
        generator (gen/phases
                   (gen/log "Workload with nemesis")
                   (->> workload
                        :generator
                        (gen/stagger    (/ (:rate opts)))
                        (gen/nemesis    (:generator nemesis))
                        (gen/time-limit (:time-limit opts)))

                   (gen/log "Final nemesis")
                   (gen/nemesis (:final-generator nemesis))

                   (gen/log (str "Quiesce for " quiesce-timeout "s..."))
                   (gen/sleep quiesce-timeout)

                   (gen/log "Final workload")
                   ; TODO: cycle concurrency number of times
                   ;       so random behavior will likely read most/all keys 
                   ;       from most/all "active" clients
                   (gen/cycle
                    concurrency
                    (->> workload
                         :final-generator
                         gen/clients
                         ; TODO: attempts to read all keys from all threads, processes, or nodes
                         ;       causes test to hang indefinitely
                         ;       (gen/each-thread)
                         ;       (gen/each-process)
                         ;       (gen/each-node)
                         )))
        generator (if-let [wrap-generator (:wrap-generator workload)]
                    (wrap-generator generator)
                    generator)]
    (merge tests/noop-test
           opts
           {:name      (test-name opts)
            :roles     (:roles workload)
            :os        debian/os
            :db        db
            :checker   (checker/compose
                        {:perf               (checker/perf
                                              {:nemeses (:perf nemesis)})
                         :timeline           (timeline/html)
                         :stats              (checker/stats)
                         :exceptions         (checker/unhandled-exceptions)
                         :logs-client        (if ignore-logs?
                                               (checker/unbridled-optimism)
                                               (checker/log-file-pattern #"(ERROR)" client-node/log-file-short))
                         :logs-spacetimedb   (if ignore-logs?
                                               (checker/unbridled-optimism)
                                               (checker/log-file-pattern #"(ERROR)" stdb/log-file-short))
                         :logs-lazyfs        (if (and lazyfs? (not ignore-logs?))
                                               (checker/log-file-pattern #"is not fully synced" stdb/log-lazyfs-short)
                                               (checker/unbridled-optimism))
                         :workload           (:checker workload)
                         :final-txns         (if check-final-txns?
                                               (stdb-checker/final-txn-ok)
                                               (checker/unbridled-optimism))
                         :clock              (checker/clock-plot)})
            :client    (:client workload)
            :fs->stdb  (:fs->stdb workload)
            :nemesis   (:nemesis nemesis)
            :generator generator})))

(def cli-opts
  "Command line options"
  [[nil "--anomalies ANOMALIES" "A list of additional anomalies to check for."
    :default  []
    :parse-fn cli/parse-comma-kws
    :validate [(partial every? all-anomalies) (str "Must be a collection of anomalies: " all-anomalies ".")]]

   [nil "--automatic-reconnect? BOOLEAN" "Should the SpacetimeDB client be configured to automatically reconnect?"
    :default  true
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   [nil "--check-final-txns? BOOLEAN" "Check that final txns are ok for all clients?"
    :default  false ; TODO: resolve end of test client startup and final reads
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   [nil "--client-timeout MS" "The number of ms to wait before timing out [[jepsen.client.Client/invoke!]]s."
    :default  30000
    :parse-fn parse-long
    :validate [pos? "Must be a positive integer"]]

   [nil "--confirmed-reads? BOOLEAN" "Writes must be confirmed durable before they are read?"
    :default  true
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   [nil "--consistency-models MODELS" "A list of consistency models we expect the transaction history to obey."
    :default  [:strict-serializable]
    :parse-fn cli/parse-comma-kws
    :validate [(partial every? all-models) (str "Must be a collection of consistency models: " all-models ".")]]

   [nil "--directory DIRECTORY" "Directory to store Elle's analysis."
    :default  "elle"
    :parse-fn str
    :validate [string? "Must be a String."]]

   [nil "--force-reinstall-repository? BOOLEAN" "Forces re-installation of repository."
    :default  false
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   [nil "--force-reinstall-spacetimedb? BOOLEAN" "Forces re-installation of SpacetimeDB."
    :default  false
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   ;; TODO: bug in SpacetimeDB is logging spurious ERRORs in client logs
   ;;       server logs errors but they don't affect db correctness
   [nil "--ignore-logs? BOOLEAN" "Ignore logs when looking for errors?"
    :default  true
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   [nil "--key-count NUMBER" "Number of distinct keys at any point."
    :default  10
    :parse-fn parse-long
    :validate [pos? "Must be a positive number."]]

   [nil "--key-dist DISTRIBUTION" "Probability distribution for keys being selected for a given operation."
    :default  :exponential
    :parse-fn keyword
    :validate [#{:exponential :uniform :zipf} "Must be one of exponential, uniform, or zipf."]]

   [nil "--kill-with SIGNAL" "What signal should we use to kill SpacetimeDB?"
    :default  :KILL
    :parse-fn keyword
    :validate [#{:KILL :TERM} (cli/one-of #{:KILL :TERM})]]

   [nil "--lazyfs? BOOLEAN" "Mount data dir in a lazy filesystem that can lose non fsync'd writes?"
    :default  false
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   [nil "--max-txn-length NUM" "Maximum number of operations per txn."
    :default  8
    :parse-fn parse-long
    :validate [pos? "Must be a positive integer."]]

   [nil "--max-writes-per-key NUM" "Maximum number of writes to an individual key."
    :default  256
    :parse-fn parse-long
    :validate [pos? "Must be a positive integer."]]

   [nil "--min-txn-length NUM" "Minimum number of operations per txn."
    :default  1
    :parse-fn parse-long
    :validate [pos? "Must be a positive integer."]]

   [nil "--nemesis FAULTS" "A comma-separated list of nemesis faults to enable"
    :parse-fn parse-nemesis-spec
    :validate [(partial every? nemeses)
               (str "Faults must be " nemeses ", or the special faults all or none.")]]

   [nil "--nemesis-interval SECS" "Roughly how long between nemesis operations."
    :default 5
    :parse-fn parse-long
    :validate [pos? "Must be a positive number."]]

   ["-r" "--rate HZ" "Approximate request rate, in hz"
    :default 100
    :parse-fn parse-long
    :validate [pos? "Must be a positive number."]]

   [nil "--spacetimedb-node NODE" "Node to install SpacetimeDB on."
    :default  stdb/spacetimedb-host-name
    :parse-fn str
    :validate [string? "Must be a String."]]

   [nil "--spacetimedb-version VERSION" "Which version of SpacetimeDB to install."
    :default  "2.17.0"
    :parse-fn str
    :validate [string? "Version must be a String."]]

   [nil "--universal-timeout MS" "The number of ms to wait before timing out operations."
    :default  3000
    :parse-fn parse-long
    :validate [pos? "Must be a positive integer"]]

   [nil "--watch-client-node? BOOLEAN" "Should client nodes be watched? i.e. have a watchdog?"
    :default  true
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   [nil "--websocket-config-toml? BOOLEAN" "Use a custom SpacetimeDB config.toml configured to timeout client websockets?"
    :default  false
    :parse-fn parse-boolean
    :validate [boolean? "Must be a boolean."]]

   ["-w" "--workload NAME" "What workload should we run?"
    :default  workload/default-workload
    :parse-fn keyword
    :validate [workload/workloads (cli/one-of workload/workloads)]]])

(defn all-tests
  "Turns CLI options into a sequence of tests."
  [opts]
  (let [nemeses   (if-let [n (:nemesis opts)] [n] all-nemeses)
        workloads (if-let [w (:workload opts)] [w] all-workloads)]
    (for [n nemeses, w workloads, _i (range (:test-count opts))]
      (spacetimedb-test (assoc opts :nemesis n :workload w)))))

(defn opt-fn
  "Transforms CLI options before execution."
  [parsed]
  parsed)

(defn -main
  "CLI.
   `lein run` to list commands."
  [& args]
  (cli/run! (merge (cli/single-test-cmd {:test-fn  spacetimedb-test
                                         :opt-spec cli-opts
                                         :opt-fn   opt-fn})
                   (cli/test-all-cmd {:tests-fn all-tests
                                      :opt-spec cli-opts
                                      :opt-fn   opt-fn})
                   (cli/serve-cmd))
            args))
