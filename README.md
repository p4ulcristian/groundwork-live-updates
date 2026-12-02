# groundwork-live-updates

A change to a table rings every open screen, and the screens that read
that table ask again. When a transaction commits, Postgres tells every
listening server which table changed: only its name, no ids, no values.
Each server tells every open sse line `{:groundwork-live-updates/changed {:table
"orders"}}`. Every answer says the tables it was read from, so the
browser's question store asks again only the watched questions that read
the changed table, and calmly: only on a page someone can see (a hidden
tab asks once when it is seen again), each question at most once in
`:ask-again-at-most-every-ms` (a burst of changes is one ask), a change
during a running ask asked once after it
([why](decisions/2026-10-27-the-browser-asks-again-calmly.md)); a writer's
own change, which the browser learns from its own write's answer, is asked
at once, past the window
([why](decisions/2026-10-27-a-writers-own-change-is-asked-again-at-once.md)); the gates
(Postgres's row rules) decide what each asker gets. groundwork-live-updates
decides no one's access.

```clojure
io.github.p4ulcristian/groundwork-live-updates {:git/tag "v0.7.1" :git/sha "d629d0a"}
```

Needs [groundwork-postgres](https://github.com/p4ulcristian/groundwork-postgres) (Postgres: the
trigger's function, listening, the tables a query reads) and
[groundwork-steps](https://github.com/p4ulcristian/groundwork-steps) (a handler's notes and the
message's log in its steps' context, the browser's no-answer refusal),
[groundwork-metrics](https://github.com/p4ulcristian/groundwork-metrics) (the app's metrics, handed
in), malli (the settings checked) and jsonista (Postgres's change messages
read). One public namespace,
`groundwork-live-updates.api`: a `.clj` for the server, a `.cljs` for the browser.

groundwork-live-updates requires no wire: it opens no line and writes on
none itself. `start-listening!` is handed, in its options, how an open line
is told a message (`:push!`, `(fn [line message])`) and what tells one line
from another (`:find-line-key`, `(fn [line])`), and the browser's store is
handed the app's send; the app plugs them into its wire (groundwork does,
with groundwork-bridge's sse lines and `send-message!`;
[why](decisions/2026-10-24-groundwork-live-updates-requires-no-wire.md)). So it
never makes a [groundwork-shaped-json](https://github.com/p4ulcristian/groundwork-shaped-json)
and takes none. Nor a log: `start-listening!` takes the app's under `:log`,
for groundwork-postgres's listener, and the notes are taken with the
message's own, `:groundwork-steps/log` ([why](decisions/2026-10-22-the-app-passes-its-log.md)).

`start-listening!` takes the app's meter under `:meter`, and the app's
table maps under `:tables`, and declares groundwork-live-updates's metrics
([why](decisions/2026-10-23-changes-and-tells-are-counted-on-the-apps-meter.md)):
`groundwork_live_updates_changes_total{table}`, each change heard, the tables that tell
as the set (another is `"other"`); `groundwork_live_updates_tells_total{message}`, each
`changed` or `missed` message written to a line; `groundwork_live_updates_listening`, 1
while the listener listens. It hands the meter to groundwork-postgres's listener, which
counts a break (`groundwork_postgres_listening_reconnects_total`); the wire counts the
open lines (groundwork-bridge's `groundwork_bridge_open_lines`).

## The api

| side | name | does |
|---|---|---|
| server | `function-files` | the `.sql` file of `groundwork_live_updates.tell()`, which the triggers call, for groundwork-postgres's `:functions` beside the app's own |
| server | `check-live-updates-of-tables` `put-live-updates-on-tables` | every table map says `:live-updates :tell` or `[:silent "why"]`; one that tells gets its triggers (groundwork-postgres's `:on-change`), a silent one `:on-change nil` |
| server | `put-table-notes-into-handlers` | every answer notes the tables its steps read (`:groundwork-steps/notes`) |
| server | `listening-settings-shape` `start-listening!` `stop-listening!` | listens on the channel `groundwork_live_updates`, tells every open line by the app's `:push!`; its batch window, waits and reconnect delay are required settings, the app's log, meter, tables, `:push!` and `:find-line-key` required options |
| server | `add-sse-line!` `remove-sse-line!` `count-open-lines` | for the app's sse open and close hooks; a line kept under its `:find-line-key` |
| both | `store-settings-shape` | the question store's settings, every key required |
| browser | `make-question-store` | answers kept by question, `[name params]`, asked through the app's send (groundwork-bridge's `send-message!` in groundwork); the page's document handed in (`{:page js/document}`), whose visibility says whether to ask again |
| browser | `watch-question!` `ask-question-again!` `find-kept-answer` | a screen watches what it shows; asked now, and again, calmly, when a table it read changes |
| browser | (a first ask out) | a change heard while a question's first ask is out is kept and weighed when its answer lands, against the tables the answer was read from: no overlap, no second ask |
| browser | `is-question-being-asked?` | whether a fresher answer is on its way: out now, or it will be asked again (after the ask that is out, at its window's end, when the page is seen, or by a gathered change) |
| browser | `hear-changed-table!` | a table changed, told by others (the sse line's message): gathered, then what read it is asked again, calmly |
| browser | `hear-own-changed-table!` | a table this browser's own write changed (its answer's notes name it): gathered, then what read it is asked again at once, past the window |
| browser | `message-shapes-by-name` `make-sse-handlers` `hear-missed-changes!` | the two messages, their shapes and handlers; after a break, every watched question asked again |

Nothing has a default: every setting is written out; a missing one
refuses, named, with every other problem at once. What stays fixed, and
why: [the decision](decisions/2026-10-22-doorbell-is-its-own-library.md)
and [listening's numbers](decisions/2026-10-22-listening-s-numbers-are-settings.md).

```clojure
(require '[groundwork-live-updates.api :as live-updates]
         '[groundwork-postgres.api :as postgres])

(def orders {:table :orders :columns […] :indexes […] :uniques [] :checks [] :references [] :triggers []
             :gates nil :live-updates :tell})
(def logs   {:table :logs :columns […] :indexes […] :uniques [] :checks [] :references [] :triggers []
             :gates nil :live-updates [:silent "no screen shows logs"]})
;; put-live-updates-on-tables writes :on-change, the triggers or nil

;; the deploy, as the role that owns the tables: groundwork-postgres makes groundwork_live_updates.tell()
;; (function-files) before the triggers that call it
(postgres/migrate! owner-pool {:tables     (live-updates/put-live-updates-on-tables [orders logs])
                             :extensions []
                             :functions  live-updates/function-files   ; with the app's own
                             :views      []}
                 changes migrate-options)

;; the server, as the app's own role (it needs no grant for groundwork-live-updates)
(def bell (live-updates/start-listening! pool {:batch-window-ms        50     ; after the first change, how long more join its batch
                                          :check-stopped-every-ms 500    ; one wait for a change, before looking whether it was stopped
                                          :reconnect-after-ms     1000   ; after a break, the wait before listening again
                                          :stop-wait-ms           2000}  ; how long stop-listening! waits
                                     {:log    log                        ; the app's: a break in listening is written to it
                                      :meter  meter                      ; the app's: changes heard, lines told, listening
                                      :tables [orders logs]                ; the tables that tell are the changes' set
                                      ;; the app's wire (groundwork's: groundwork-bridge's sse lines)
                                      :push!         #(bridge/send-message-on-sse-line! %1 %2 nil)
                                      :find-line-key :groundwork-bridge/channel}))
;; plugged into the app's wire, as groundwork does it with groundwork-bridge
(bridge/make-routes-for-messages
 (live-updates/put-table-notes-into-handlers handlers)   ; each writes out :run-steps-in, nil for none
 settings
 {:shaper         shaper                                  ; the app's; each line carries it
  :log          log                                   ; the app's; each message's steps get one with its request id
  :meter        meter                                 ; the app's; bridge's metrics
  :on-sse-open  #(live-updates/add-sse-line! bell %)
  :on-sse-close #(live-updates/remove-sse-line! bell %)
  …})

;; the browser, plugged into the wire the same way
(def store (live-updates/make-question-store #(bridge/send-message! (:http addresses) shapes-by-name % {:shaper shaper :headers {} :keep-alive? false})
                                         {:gather-changes-ms          50       ; changes heard together, one round of asking
                                          :keep-unwatched-answers-ms  300000   ; an unwatched answer is kept this long
                                          :ask-again-at-most-every-ms 2000}    ; each question asked again at most once in this
                                         {:page js/document}))                ; a page nobody sees asks again once, when seen
(bridge/open-sse-line! (:sse addresses) (merge shapes-by-name live-updates/message-shapes-by-name)
                         (live-updates/make-sse-handlers store)
                         {:shaper               shaper
                          :on-open            #(when % (live-updates/hear-missed-changes! store))
                          :on-break           nil                  ; or (fn []), once per break
                          :reconnect-after-ms sse-reconnect-after-ms})
(def stop (live-updates/watch-question! store [:orders/of-shop {:shop/id shop-id}] show-orders!))
```

## On Node

A Groundwork app whose server is ClojureScript on Node
([groundwork-node](https://github.com/p4ulcristian/groundwork-node)) takes the server half
from `groundwork-live-updates.node`: the same messages, notes and table names as the JVM
half, so the browser half and groundwork-screens can't tell the two apart. What the JVM
gets from groundwork-postgres, the Node half does itself, with the app's node-postgres pool.

| name | does |
|---|---|
| `setup-statements` | the deploy's statements, for the app's migration as the tables' owner: the folder `groundwork_live_updates`, the very `tell.sql`, and three statement triggers per table that tells (`{:folder "public" :table "orders" :live-updates :tell}` or `[:silent "why"]`, every table written out); safe to run again |
| `start-listening!` `stop-listening!` `is-listening?` | LISTEN on one connection of the pool; `listening-settings-shape` as on the JVM (`:check-stopped-every-ms` unused); options `:log`, `:tables`, `:push!`, `:find-line-key`, all required; after a break it listens again and tells every line `missed` |
| `add-sse-line!` `remove-sse-line!` `count-open-lines` | for groundwork-node's `:on-sse-open` / `:on-sse-close` |
| `put-table-notes-into-handlers` `note-query!` | each answer notes `{:tables [...]}` (or `"any"`) from what its steps' queries named: the app's query function calls `(note-query! sql default-folder)` with each statement; gathered per handler with `node:async_hooks`, promises included |
| `note-tables!` | notes tables by name (or `:unknown`) when the SQL doesn't say them: a view's base tables, which the view itself never tells |
| `list-tables-in-sql` | the tables a statement reads or writes (FROM, JOIN, INTO, UPDATE, DELETE FROM), a WITH's own names left out, Postgres's set functions reading none, any other table function `:unknown` |

```clojure
(require '[groundwork-live-updates.node :as live] '[groundwork-node.api :as node])

(def tables [{:folder "public" :table "orders" :live-updates :tell}
             {:folder "public" :table "logs"   :live-updates [:silent "no screen shows logs"]}])
;; the deploy: (doseq [sql (live/setup-statements tables)] (run-as-owner! sql))

(def bell (live/start-listening! pool {:batch-window-ms 50 :check-stopped-every-ms 500 :reconnect-after-ms 1000 :stop-wait-ms 2000}
                                 {:log log :tables tables
                                  :push! #(node/send-message-on-sse-line! %1 %2 nil)
                                  :find-line-key #(:groundwork-node/id %)}))
(def open-line! (node/make-sse-answerer {:shaper shaper :log log :lines (node/make-sse-lines) :ping-every-ms 15000
                                         :sse-reconnect-after-ms 3000
                                         :on-sse-open #(live/add-sse-line! bell %) :on-sse-close #(live/remove-sse-line! bell %)}))
(def answer! (node/make-http-answerer (live/put-table-notes-into-handlers handlers) {:shaper shaper :log log :max-body-bytes 1048576}))
;; and in the app's query function: (live/note-query! sql "public")
```

## Tests

```sh
clojure -X:test                              # the server; the Postgres one is skipped without a database
npm install && npx shadow-cljs compile test  # the browser's store, on node

# with a throwaway Postgres:
initdb -D /tmp/live-updates-pg -A trust -U "$USER"
pg_ctl -D /tmp/live-updates-pg -o "-p 5499 -k /tmp -c listen_addresses=localhost" -l /tmp/live-updates-pg.log start
LIVE_UPDATES_TEST_PORT=5499 LIVE_UPDATES_TEST_USER=$USER clojure -X:test
pg_ctl -D /tmp/live-updates-pg stop
```

Why it is the way it is: [`decisions/`](decisions/README.md).

MIT license.
