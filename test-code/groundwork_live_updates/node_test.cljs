(ns groundwork-live-updates.node-test
  "The Node server half: the tables a statement names, the deploy's statements, an
   answer's notes through groundwork-node, and, with LIVE_UPDATES_TEST_PORT (a throwaway
   Postgres, see README.md), a real LISTEN: a change told to the open lines, a break
   told as missed."
  (:require ["pg" :as pg]
            [cljs.test :refer [async deftest is testing]]
            [clojure.string :as str]
            [groundwork-live-updates.node :as live]
            [groundwork-node.api :as node]
            [groundwork-shaped-json.api :as shaped-json]
            [groundwork-steps.api :as steps]))

(deftest names-of-tables
  (is (= "orders" (live/name-of-table "public" "orders")))
  (is (= "billing/invoices" (live/name-of-table "billing" "invoices")))
  (is (= "billing/invoices" (live/turn-payload-into-table "{\"folder\":\"billing\",\"table\":\"invoices\"}"))))

(deftest tables-in-sql
  (testing "reads, joins, folders, quotes"
    (is (= ["orders"] (live/list-tables-in-sql "SELECT * FROM orders WHERE id = $1" "public")))
    (is (= ["s/orders" "s/shops"] (live/list-tables-in-sql "select o.id from orders o join shops s on s.id = o.shop_id" "s")))
    (is (= ["billing/invoices"] (live/list-tables-in-sql "SELECT 1 FROM billing.invoices" "public")))
    (is (= ["My Table"] (live/list-tables-in-sql "SELECT 1 FROM \"My Table\"" "public"))))
  (testing "writes"
    (is (= ["orders"] (live/list-tables-in-sql "INSERT INTO orders (a) VALUES (1)" "public")))
    (is (= ["orders"] (live/list-tables-in-sql "UPDATE orders SET a = 1" "public")))
    (is (= ["orders"] (live/list-tables-in-sql "DELETE FROM orders WHERE id = 1" "public"))))
  (testing "what is not a table"
    (is (= ["orders"] (live/list-tables-in-sql "WITH recent AS (SELECT * FROM orders) SELECT * FROM recent" "public")))
    (is (= ["orders"] (live/list-tables-in-sql "SELECT 'from shops' FROM orders -- join people\n" "public")))
    (is (= [] (live/list-tables-in-sql "SELECT now()" "public")))
    (is (= [] (live/list-tables-in-sql "SELECT * FROM generate_series(1, 3)" "public")))
    (is (= ["orders"] (live/list-tables-in-sql "SELECT * FROM orders o JOIN LATERAL jsonb_array_elements(o.items) i ON true" "public")))
    (is (= :unknown (live/list-tables-in-sql "SELECT * FROM my_report(1, 3)" "public"))))
  (testing "words that look like a table's keyword but aren't"
    (is (= ["people"] (live/list-tables-in-sql "INSERT INTO people (email) VALUES ($1) ON CONFLICT (email) DO UPDATE SET last_seen = now()" "public")))
    (is (= ["jobs"] (live/list-tables-in-sql "SELECT id FROM jobs WHERE state = 'new' FOR UPDATE SKIP LOCKED" "public")))
    (is (= ["jobs"] (live/list-tables-in-sql "SELECT extract(epoch FROM j.at), substring(j.name FROM 2), trim(both FROM j.name) FROM jobs j" "public")))
    (is (= ["jobs"] (live/list-tables-in-sql "SELECT 1 FROM jobs WHERE a IS DISTINCT FROM b" "public")))
    (is (= [] (live/list-tables-in-sql "CREATE TABLE IF NOT EXISTS jobs (id int)" "public")))))

(deftest the-deploys-statements
  (let [sql (live/setup-statements [{:folder "public" :table "orders" :live-updates :tell}
                                    {:folder "public" :table "logs" :live-updates [:silent "nobody shows logs"]}])]
    (is (= "CREATE SCHEMA IF NOT EXISTS groundwork_live_updates" (first sql)))
    (is (str/includes? (second sql) "groundwork_live_updates.tell()"))
    (is (= 3 (count (filter #(str/starts-with? % "CREATE TRIGGER") sql))))
    (is (some #(str/includes? % "AFTER UPDATE ON \"public\".\"orders\" REFERENCING OLD TABLE AS groundwork_postgres_old_rows NEW TABLE AS groundwork_postgres_new_rows FOR EACH STATEMENT") sql))
    (is (= 6 (count (filter #(str/starts-with? % "DROP TRIGGER") sql)))))
  (is (thrown-with-msg? js/Error #"bad tables" (live/setup-statements [{:folder "public" :table "orders"}]))))

(def shaper (shaped-json/make-shaper-from-settings {:most-shapes-kept 100 :most-keys-kept 1000 :exact-decimals nil}))

(defn- fake-query! [sql]
  ;; as an app's query function: notes the statement, answers a moment later
  (live/note-query! sql "public")
  (js/Promise. (fn [resolve] (js/setTimeout #(resolve [{:id 1}]) 5))))

(def handlers
  (live/put-table-notes-into-handlers
   {:orders/all {:params-shape nil :answer-shape nil :refusals {}
                 :steps [{:name :read
                          :enter (fn [c] (-> (fake-query! "SELECT * FROM orders JOIN shops ON true")
                                             (.then (fn [_] (fake-query! "SELECT * FROM people")))
                                             (.then (fn [r] (live/note-tables! ["people" "carts"]) r))
                                             (.then #(steps/add-answer-to-context c %))))}]}
    :orders/odd {:params-shape nil :answer-shape nil :refusals {}
                 :steps [{:name :read :enter (fn [c] (.then (fake-query! "SELECT * FROM my_report($1)") #(steps/add-answer-to-context c %)))}]}}))

(deftest an-answer-notes-the-tables-it-read
  (async done
    (-> (node/answer-message handlers nil {:orders/all {} :orders/odd {}} {:shaper shaper :log (fn [& _]) :max-body-bytes 1000})
        (.then (fn [a]
                 (is (= {:tables ["carts" "orders" "people" "shops"]} (get-in a [:groundwork-steps/notes :orders/all])))
                 (is (= {:tables "any"} (get-in a [:groundwork-steps/notes :orders/odd])))
                 ;; outside a handler, nothing is gathered
                 (is (nil? (live/note-query! "SELECT * FROM orders")))
                 (is (nil? (live/note-tables! ["orders"])))
                 (done))))))

;; -----------------------------------------------------------------------------
;; A real Postgres

(def port (some-> (aget js/process.env "LIVE_UPDATES_TEST_PORT") js/Number))

(def settings {:batch-window-ms 20 :check-stopped-every-ms 100 :reconnect-after-ms 100 :stop-wait-ms 1000})

(defn- wait-until [f ms]
  (js/Promise. (fn [resolve reject]
                 (let [start (js/Date.now)]
                   ((fn check [] (cond (f) (resolve true)
                                       (> (- (js/Date.now) start) ms) (reject (js/Error. "timed out"))
                                       :else (js/setTimeout check 20))))))))

(deftest a-change-rings-the-open-lines
  (if-not port
    (is true "no LIVE_UPDATES_TEST_PORT: the Postgres test is skipped")
    (async done
      (let [pool (pg/Pool. #js {:host "/tmp" :port port :database "postgres" :user (aget js/process.env "LIVE_UPDATES_TEST_USER")})
            heard (atom [])
            tables [{:folder "public" :table "live_orders" :live-updates :tell}
                    {:folder "public" :table "live_logs" :live-updates [:silent "a test"]}]
            run-all! (fn [stmts] (reduce (fn [p s] (.then p #(.query pool s))) (js/Promise.resolve nil) stmts))
            bell (atom nil)
            fail (fn [e] (is false (str e)) (.end pool) (done))]
        (-> (run-all! ["DROP TABLE IF EXISTS live_orders" "DROP TABLE IF EXISTS live_logs"
                       "CREATE TABLE live_orders (id int)" "CREATE TABLE live_logs (id int)"])
            (.then #(run-all! (live/setup-statements tables)))
            (.then (fn [_]
                     (reset! bell (live/start-listening! pool settings {:log (fn [& _]) :tables tables
                                                                       :push! (fn [line m] (swap! heard conj [line m]))
                                                                       :find-line-key identity}))
                     (live/add-sse-line! @bell :line-a)
                     (live/add-sse-line! @bell :line-b)
                     (wait-until #(live/is-listening? @bell) 3000)))
            (.then #(.query pool "INSERT INTO live_orders VALUES (1), (2)"))
            (.then #(.query pool "INSERT INTO live_logs VALUES (1)"))
            (.then #(.query pool "UPDATE live_orders SET id = 3 WHERE id = 99"))   ; no row changed: nothing told
            (.then #(wait-until (fn [] (= 2 (count @heard))) 3000))
            (.then (fn [_]
                     (js/Promise. (fn [r] (js/setTimeout r 200)))))
            (.then (fn [_]
                     (is (= #{[:line-a {:groundwork-live-updates/changed {:table "live_orders"}}]
                              [:line-b {:groundwork-live-updates/changed {:table "live_orders"}}]}
                            (set @heard)))
                     (reset! heard [])
                     (live/remove-sse-line! @bell :line-b)
                     (is (= 1 (live/count-open-lines @bell)))
                     ;; a break: the listening connection is cut; it listens again and says so
                     (.query pool "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE query = 'LISTEN groundwork_live_updates'")))
            (.then #(wait-until (fn [] (some (fn [[_ m]] (= m live/missed-message)) @heard)) 5000))
            (.then #(wait-until (fn [] (live/is-listening? @bell)) 3000))
            (.then #(.query pool "DELETE FROM live_orders"))
            (.then #(wait-until (fn [] (some (fn [[_ m]] (= m (live/changed-message "live_orders"))) @heard)) 3000))
            (.then #(live/stop-listening! @bell))
            (.then (fn [_] (is (not (live/is-listening? @bell))) (.end pool) (done)))
            (.catch fail))))))
