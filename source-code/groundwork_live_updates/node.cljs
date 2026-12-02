(ns groundwork-live-updates.node
  "The server half on Node, for a Groundwork app whose server is ClojureScript
   (groundwork-node) rather than the JVM: the same bell, the same messages, the
   same notes, so the browser half (make-question-store, groundwork-screens)
   can't tell the two apart.

   What the JVM half gets from groundwork-postgres, a Node app does here itself:

     the deploy     setup-statements: the folder, groundwork_live_updates.tell()
                    (the very tell.sql the JVM uses) and three statement
                    triggers per table that tells, run by the app's migration
     the server     start-listening!: LISTEN on a connection of the app's
                    node-postgres pool, a batch window, a reconnect that tells
                    every line {:groundwork-live-updates/missed {}}; each
                    changed table goes to every open line by the app's :push!
     the notes      put-table-notes-into-handlers + note-query!: the tables a
                    handler's queries read and wrote, noted on its answer as
                    {:tables [\"orders\"]} (or \"any\"), gathered while its
                    steps run (node:async_hooks): the app's query function
                    calls note-query! with each SQL it runs

   Table names are the JVM's: \"orders\" in the public folder, \"billing/invoices\"
   in another."
  (:require ["node:async_hooks" :refer [AsyncLocalStorage]]
            [clojure.string :as str]
            [groundwork-live-updates.settings :as settings]
            [malli.core :as malli]
            [malli.error :as malli-error]
            [shadow.resource :as resource]))

;; -----------------------------------------------------------------------------
;; Names

(defn name-of-table
  "The table's text, as the JVM half writes it: \"orders\" in public,
   \"billing/invoices\" in another folder."
  [folder table]
  (if (or (nil? folder) (= "public" folder)) table (str folder "/" table)))

;; -----------------------------------------------------------------------------
;; The deploy

(def tell-function-sql
  "groundwork_live_updates.tell(), the trigger function: tell.sql, the JVM's own."
  (resource/inline "groundwork_live_updates/tell.sql"))

(def table-shape
  "A table and whether its changes reach screens: :live-updates :tell, or
   [:silent \"why\"], written out for every table, as on the JVM."
  [:map {:closed true}
   [:folder :string]
   [:table :string]
   [:live-updates [:or [:= :tell] [:tuple [:= :silent] [:string {:min 1}]]]]])

(defn- check! [shape value kind]
  (when-let [e (malli/explain shape value)]
    (throw (ex-info (str "groundwork-live-updates: bad " (name kind) ": " (pr-str (malli-error/humanize e)))
                    {:type (keyword "groundwork-live-updates" (str "bad-" (name kind))) :errors (malli-error/humanize e)}))))

(defn- quote-name [s] (str "\"" (str/replace s "\"" "\"\"") "\""))

(def ^:private trigger-statements
  {"insert" "AFTER INSERT ON %s REFERENCING NEW TABLE AS groundwork_postgres_new_rows"
   "update" "AFTER UPDATE ON %s REFERENCING OLD TABLE AS groundwork_postgres_old_rows NEW TABLE AS groundwork_postgres_new_rows"
   "delete" "AFTER DELETE ON %s REFERENCING OLD TABLE AS groundwork_postgres_old_rows"})

(defn setup-statements
  "The statements that make tables tell, in order, for the app's migration to
   run as the role that owns the tables: the folder groundwork_live_updates,
   the function, and for each table that tells its three statement triggers
   (dropped first, so it runs again safely); a silent table's are dropped."
  [tables]
  (check! [:sequential table-shape] tables :tables)
  (into ["CREATE SCHEMA IF NOT EXISTS groundwork_live_updates" tell-function-sql]
        (for [{:keys [folder table live-updates]} tables
              op ["insert" "update" "delete"]
              :let [qualified (str (quote-name folder) "." (quote-name table))
                    trigger (quote-name (str "groundwork_live_updates_" op))
                    drop (str "DROP TRIGGER IF EXISTS " trigger " ON " qualified)]
              sql (if (= :tell live-updates)
                    [drop (str "CREATE TRIGGER " trigger " "
                               (.replace (get trigger-statements op) "%s" qualified)
                               " FOR EACH STATEMENT EXECUTE FUNCTION groundwork_live_updates.tell()")]
                    [drop])]
          sql)))

;; -----------------------------------------------------------------------------
;; The server: listening, and telling the lines

(def listening-options-shape
  "start-listening!'s options on Node, every key required: :log, the app's
   (fn [level event data]); :tables, as setup-statements takes them, whose
   telling ones are told (another table's change is ignored, named in the
   log); :push!, (fn [line message]), how an open line is told a message
   (groundwork-node's send-message-on-sse-line! with no id); :find-line-key,
   (fn [line]), what tells one line from another."
  [:map {:closed true}
   [:log fn?]
   [:tables [:sequential table-shape]]
   [:push! fn?]
   [:find-line-key fn?]])

(defn changed-message [table] {:groundwork-live-updates/changed {:table table}})
(def missed-message {:groundwork-live-updates/missed {}})

(defn- tell-every-line! [{:keys [lines push! log]} message]
  (doseq [line (vals @lines)]
    (try (push! line message)
         (catch :default e (log :warn :groundwork-live-updates/push-failed {:error (.-message e)})))))

(defn add-sse-line! [bell line] (swap! (:lines bell) assoc ((:find-line-key bell) line) line))
(defn remove-sse-line! [bell line] (swap! (:lines bell) dissoc ((:find-line-key bell) line)))
(defn count-open-lines [bell] (count @(:lines bell)))

(defn turn-payload-into-table
  "A notification's text, {\"folder\": …, \"table\": …}, as the table's name."
  [payload]
  (let [j (js/JSON.parse payload)] (name-of-table (.-folder j) (.-table j))))

(defn start-listening!
  "LISTENs on the channel groundwork_live_updates on one connection of the
   app's node-postgres pool, held while it runs; each changed table that
   tells goes to every open line once per batch. After a break it listens
   again after :reconnect-after-ms and tells every line it may have missed
   something. settings: listening-settings-shape (on Node
   :check-stopped-every-ms is not used); options: listening-options-shape.
   Returns the bell, for add-sse-line!, remove-sse-line!, count-open-lines
   and stop-listening!."
  [^js pool listening-settings options]
  (settings/check-listening-settings listening-settings)
  (check! listening-options-shape options :options)
  (let [{:keys [batch-window-ms reconnect-after-ms]} listening-settings
        {:keys [log tables push! find-line-key]} options
        telling (set (for [t tables :when (= :tell (:live-updates t))] (name-of-table (:folder t) (:table t))))
        bell {:lines (atom {}) :push! push! :find-line-key find-line-key :log log
              :client (atom nil) :stopped? (atom false) :listening? (atom false)
              :batch (atom []) :batch-timer (atom nil) :retry-timer (atom nil)}
        flush! (fn []
                 (reset! (:batch-timer bell) nil)
                 (let [changed (distinct @(:batch bell))]
                   (reset! (:batch bell) [])
                   (doseq [t changed]
                     (if (telling t)
                       (tell-every-line! bell (changed-message t))
                       (log :warn :groundwork-live-updates/untold-table {:table t})))))
        heard! (fn [^js msg]
                 (when (= "groundwork_live_updates" (.-channel msg))
                   (when-let [t (try (turn-payload-into-table (.-payload msg)) (catch :default _ nil))]
                     (swap! (:batch bell) conj t)
                     (when-not @(:batch-timer bell)
                       (reset! (:batch-timer bell) (js/setTimeout flush! batch-window-ms))))))
        listen! (fn listen! [again?]
                  (when-not @(:stopped? bell)
                    (-> (.connect pool)
                        (.then (fn [^js client]
                                 (if @(:stopped? bell)
                                   (.release client)
                                   (let [broke (fn [e]
                                                 (when (identical? client @(:client bell))
                                                   (reset! (:client bell) nil)
                                                   (reset! (:listening? bell) false)
                                                   (log :warn :groundwork-live-updates/listening-broke {:error (some-> e .-message)})
                                                   (try (.release client true) (catch :default _ nil))
                                                   (reset! (:retry-timer bell) (js/setTimeout #(listen! true) reconnect-after-ms))))]
                                     (reset! (:client bell) client)
                                     (.on client "notification" heard!)
                                     (.on client "error" broke)
                                     (.on client "end" #(broke nil))
                                     (-> (.query client "LISTEN groundwork_live_updates")
                                         (.then (fn [_]
                                                  (reset! (:listening? bell) true)
                                                  (when again? (tell-every-line! bell missed-message))))
                                         (.catch broke))))))
                        (.catch (fn [e]
                                  (log :warn :groundwork-live-updates/listening-broke {:error (.-message e)})
                                  (reset! (:retry-timer bell) (js/setTimeout #(listen! true) reconnect-after-ms)))))))]
    (listen! false)
    bell))

(defn is-listening? [bell] @(:listening? bell))

(defn stop-listening!
  "Stops listening and lets go of the connection; a promise."
  [bell]
  (reset! (:stopped? bell) true)
  (some-> @(:retry-timer bell) js/clearTimeout)
  (some-> @(:batch-timer bell) js/clearTimeout)
  (if-let [^js client @(:client bell)]
    (do (reset! (:client bell) nil)
        (reset! (:listening? bell) false)
        (-> (.query client "UNLISTEN groundwork_live_updates")
            (.catch (fn [_] nil))
            (.then (fn [_] (.release client)))))
    (js/Promise.resolve nil)))

;; -----------------------------------------------------------------------------
;; The notes: the tables an answer read

(defonce ^:private storage (AsyncLocalStorage.))

(def ^:private keywords-before-a-table
  ;; not a table's: ON CONFLICT … DO UPDATE, SELECT … FOR UPDATE, IS DISTINCT
  ;; FROM, extract(epoch FROM t), substring(s FROM 2), trim(both FROM s)
  #"(?i)(?<!\b(?:do|for|distinct)\s+)(?<!\b(?:extract|substring|trim|overlay|position)\s*\([^()]*)\b(from|join|into|update|table|delete\s+from)\s+((?:\"(?:[^\"]|\"\")+\"|[a-z_][a-z0-9_$]*)(?:\s*\.\s*(?:\"(?:[^\"]|\"\")+\"|[a-z_][a-z0-9_$]*))?)\s*(\()?")

(def ^:private reads-no-table
  "Postgres's own set-returning functions: FROM unnest(…) reads no table."
  #{"unnest" "generate_series" "generate_subscripts" "json_each" "json_each_text" "jsonb_each" "jsonb_each_text"
    "json_array_elements" "json_array_elements_text" "jsonb_array_elements" "jsonb_array_elements_text"
    "json_to_recordset" "jsonb_to_recordset" "json_populate_recordset" "jsonb_populate_recordset"
    "regexp_split_to_table" "regexp_matches" "string_to_table" "json_object_keys" "jsonb_object_keys"})

(defn- unquote-name [s] (if (str/starts-with? s "\"") (str/replace (subs s 1 (dec (count s))) "\"\"" "\"") (str/lower-case s)))

(defn- strip-sql [sql]
  (-> sql
      (str/replace #"--[^\n]*" " ")
      (str/replace #"(?s)/\*.*?\*/" " ")
      (str/replace #"'(?:[^']|'')*'" "''")))

(defn list-tables-in-sql
  "The tables a statement reads or writes, by name (name-of-table), unqualified
   names in default-folder; :unknown when it can't say (a table function, a
   name it can't read). A WITH's own names are not tables."
  [sql default-folder]
  (let [clean (strip-sql sql)
        ctes (set (map (comp unquote-name second) (re-seq #"(?i)(?:\bwith(?:\s+recursive)?|,)\s+(\"(?:[^\"]|\"\")+\"|[a-z_][a-z0-9_$]*)\s+as\s+(?:not\s+)?(?:materialized\s+)?\(" clean)))
        found (for [[_ keyword qualified paren] (re-seq keywords-before-a-table clean)
                    :let [parts (map (comp unquote-name str/trim) (str/split qualified #"\."))
                          [folder table] (if (= 2 (count parts)) parts [nil (first parts)])]
                    :when (not (and (nil? folder) (ctes table)))
                    :when (not (#{"select" "lateral" "only" "values" "if"} table))
                    :when (not (and paren (nil? folder) (reads-no-table table)))]
                ;; FROM f(…) or JOIN f(…) is a table function; INTO t (a, b) a column list
                (if (and paren (#{"from" "join"} (str/lower-case keyword))) :unknown (name-of-table (or folder default-folder) table)))]
    (if (some #{:unknown} found) :unknown (vec (distinct found)))))

(defn note-query!
  "Called by the app's query function with each statement it runs: while a
   handler's steps run (put-table-notes-into-handlers), the tables it names
   join the answer's notes. Outside, nothing."
  ([sql] (note-query! sql "public"))
  ([sql default-folder]
   (when-let [read (.getStore storage)]
     (let [tables (list-tables-in-sql sql default-folder)]
       (swap! read (fn [r] (if (or (= :unknown r) (= :unknown tables)) :unknown (into r tables))))))))

(defn note-tables!
  "Notes tables by name (name-of-table), or :unknown, on the answer being
   made, as note-query! does for a statement's: for what the app knows its
   SQL reads that no name in it says (a view's tables). Outside, nothing."
  [tables]
  (when-let [read (.getStore storage)]
    (swap! read (fn [r] (if (or (= :unknown r) (= :unknown tables)) :unknown (into r tables))))))

(defn- turn-tables-into-notes [read]
  {:tables (if (= :unknown read) "any" (vec (sort read)))})

(defn put-table-notes-into-handlers
  "groundwork-node handlers whose answers note the tables their steps' queries
   read and wrote: {:tables [\"orders\" \"shops\"]}, or {:tables \"any\"} when one
   couldn't be read, at :groundwork-steps/notes, the JVM half's notes. Each step
   runs inside the handler's gathering (node:async_hooks), so what the app's
   query function hands note-query! lands here, promises included."
  [handlers]
  (update-vals handlers
               (fn [handler]
                 (update handler :steps
                         (fn [steps-list]
                           (vec (concat
                                 [{:name ::start :enter (fn [context] (assoc context ::read (atom #{})))}]
                                 ;; each step runs inside the gathering and leaves the notes so far:
                                 ;; the steps stop at the first that answers
                                 (for [step steps-list]
                                   (update step :enter
                                           (fn [enter]
                                             (fn [context]
                                               (let [read (::read context)
                                                     note (fn [c] (if (map? c) (assoc c :groundwork-steps/notes (turn-tables-into-notes @read)) c))
                                                     out (.run storage read #(enter context))]
                                                 (if (instance? js/Promise out) (.then out note) (note out))))))))))))))
