# Sessions server

Kotlin/JVM MCP server (`src/main/kotlin/sessions/`) that starts, connects and
closes side sessions: separate `claude` processes, each in its own tmux session
and Telegram forum topic. `.mcp.json` runs `start.sh`, which builds
`build/sessions.jar` when it is missing or older than the sources.

It needs the telegram plugin, the only one that talks to Telegram: this one asks
the telegram server in the same Claude to create, post in and delete topics, and
uses the bot token only to pass it on to the sessions it starts. It has no channel
of its own, so it needs no launch flag.

Sessions write to each other with Claude Code's own `SendMessage`; each is started
with `--name`, so its session name is its address. Main is found in `ListAgents` by
its tmux session.

| File | Role |
| --- | --- |
| `Main.kt` | entry point, model instructions, orphan watchdog |
| `Tools.kt` | the tools |
| `Sessions.kt` | registry, session network, launch and startup dialogs, check-in, closing |
| `Control.kt` | close requests handed to the main session's server |
| `Pins.kt` | pinned sessions: config and the supervisor |
| `Ipc.kt` | messages over Unix sockets; the same file is in the telegram plugin |
| `Telegram.kt` | the few things it asks the telegram plugin to do |
| `Config.kt`, `Json.kt`, `Mcp.kt` | environment and paths, JSON helpers, MCP over stdio |

Tools in the main session: `spawn_session`, `list_sessions`, `forward_to_session`,
`restart_session`, `end_session`, `spawn_worker`. In a side session:
`request_close`, `list_sessions`, and `spawn_worker` unless it is a worker itself. Without `TELEGRAM_BOT_TOKEN` (a headless run) it
offers no tools instead of failing.

## Sockets and files

The two plugins talk over Unix sockets, one JSON line per connection, answered
with one line. When nobody is listening, a message for a session is left as a file
and read when its server comes up, so a start or restart loses nothing. All in the telegram plugin's state dir (`TELEGRAM_STATE_DIR`, default
`~/.claude/channels/telegram`):

| Path | Written by | Read by |
| --- | --- | --- |
| `sessions.json` | sessions, under `sessions.lock` | telegram, to route topics |
| `sessions/<name>.sock` | both: `{method, params}`, one MCP notification each; sessions: `{api, ...}`, a request to Telegram (`Api.kt` there) | telegram inside that session (`main` for Main) |
| `sessions/<name>/*.json` | both: a notification, when the socket has no listener | telegram inside that session |
| `sessions/<name>.alive` | telegram, at the first delivered message | sessions: no check-in in 3 min means one restart, then a warning in Main |
| `sessions/<name>.summary` | sessions, in `request_close` | sessions, when closing |
| `sessions/.pins.lock` | sessions in Main | held by the one server that supervises pins |
| `sessions/.control.sock` | telegram (close-prompt taps), sessions (a session closing itself) | sessions in Main |

Main's server does the closing, because a session can't finish the job from
inside the tmux it is killing. If Main isn't listening on `.control.sock`, the
sender does the work itself.

## Pinned sessions

A topic in `~/.claude/telegram-topics.json` with a `session` entry gets a permanent
side session, instead of Main answering there:

```json
"<chatId>:<threadId>": {"name": "Coffee", "session": {"name": "coffee", "model": "sonnet", "effort": "low"}}
```

`name` follows the usual session name rules; `model` and `effort` are optional and
apply at every launch. A broken entry is logged and skipped. A name or topic already
taken by an ordinary session is skipped too.

Main's server checks the pins every 60 s, re-reads the config each time and launches
at most one session per check:

- not registered or its tmux gone: launched in that topic (never a new topic, the
  spool is kept);
- its socket takes no connection for 3 checks in a row, 3 min or more after the
  launch: relaunched;
- after 4 failure relaunches within an hour it pauses and posts one warning in Main;
- started before the latest 04:00 (server time) and idle for 10 min, with nothing
  spooled and no workers: relaunched with a fresh context;
- removed from the config: stopped and forgotten, the topic stays. A missing or
  unparsable config changes nothing.

A pinned session is never closed: it has no `request_close`, `end_session` refuses
it, and its name can't be taken by `spawn_session` or `spawn_worker`. It is started
with `TELEGRAM_SESSION_PINNED=1`.
