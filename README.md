# tmux-pair

A shared, auditable shell for you and an AI agent, on a remote machine or your own: you watch every
command, step in at any time, and keep a record of who ran what.

An agent running `ssh host 'cmd'` on your server, or commands in its own shell tool, works out of sight.
With tmux-pair you don't have to trust it, you can check it:

- See: its commands run in a tmux pane you watch, and you can type into the same shell at any time.
- Know who: every line it sends is tagged with its name and session ID; untagged lines are yours.
- Keep the record: every session leaves a log on your machine.

Works with Claude Code and Codex CLI without setup, and with any other agent or script that names itself.

```
your terminal ── tmux attach ──┐
                               ▼
                     tmux pane: ssh myhost ──► shell on myhost
                               ▲      │
agent ── tmux-pair send ───────┘      └──► log on your machine
```

## Requirements

- On your machine: [Babashka](https://babashka.org), [bbin](https://github.com/babashka/bbin), tmux 3.8a or
  newer, ssh.
- On the target machine (remote, or your own): bash 5 or newer, and sshd if remote. On macOS:
  `brew install bash` (`/bin/bash` 3.2 is too old). Nothing else is installed or changed there.

Linux and macOS.

## Install

```
bbin install io.github.aadrian/tmux-pair
```

Optional: bash completion (subcommands, options, hosts), see [Completion](#completion).

## Quick start

1. In your terminal, open a pair session (`myhost` is a `Host` alias from `~/.ssh/config`):

   ```
   tmux-pair start myhost "check updates"
   ```

   It connects and attaches you to the pane. Log in there if ssh asks for a password.

2. Tell your agent to work on `myhost` through tmux-pair (see [Telling your agent](#telling-your-agent)).
   It runs:

   ```
   $ tmux-pair send myhost 'uptime' --wait
    11:03:41 up 12 days,  3:02,  1 user,  load average: 0.08, 0.03, 0.01
   ```

3. You see the command in the pane, tagged with the agent's name and session:

   ```
   me@myhost:~$ uptime   # [claude 4c61d2db]
    11:03:41 up 12 days,  3:02,  1 user,  load average: 0.08, 0.03, 0.01
   ```

4. When done, in your terminal:

   ```
   tmux-pair stop myhost
   ```

   The log is in `~/.local/share/tmux-pair/myhost/` (see [Logs](#logs)).

## Telling your agent

[docs/agents.md](docs/agents.md) holds instructions for the agent: use tmux-pair instead of ssh, one
readable line per send, let you answer prompts, report refusals. Add it to your project's `AGENTS.md`, or your
agent's own instruction file (e.g. `CLAUDE.md`):

```
curl -fsSL https://raw.githubusercontent.com/aadrian/tmux-pair/master/docs/agents.md >> AGENTS.md
```

## Commands

```
tmux-pair start <host> [purpose]   you: open the pair session for <host> and attach to it
tmux-pair send <host> '<cmd>'      agent: type one command line into the pane
          [--wait [--timeout <s>]]   wait for it to finish and print its output (default timeout 60 s)
          [--force]                  send even while a command is still running
          [--agent <name>:<id>]      who sends (see Who sends)
tmux-pair read <host> [--lines n]  agent: the last lines of the pane (default 50)
tmux-pair stop <host>              you: close the pair session and finish the log
tmux-pair ls [--hosts]             the running pair sessions
```

One pair session per host. If ssh dropped (e.g. the remote machine rebooted), `start` reconnects in the same
pane and the same log. Exit codes: 0 ok, 1 error, 2 usage.

## Limits of trust

`send` refuses when nobody is watching, while a command is still running, or when the line could run
differently than it reads. tmux-pair is the visible channel, not a sandbox: the agent runs as your user and
could still call `ssh` directly, so deny that in the agent's permission settings. Details:
[docs/development.md](docs/development.md#what-it-guarantees).

## Who sends

Claude Code and Codex CLI are recognized from the session variables they set. Any other agent or script
names itself: `TMUX_PAIR_AGENT=<name>:<session-id>` or `send --agent <name>:<session-id>`. Without an
identity `send` refuses. Details: [docs/configuration.md](docs/configuration.md#who-sends).

## Logs

Per host, under `~/.local/share/tmux-pair/<host>/`:

```
sessions.md                  index: start, purpose, which agents joined, attach/detach, stop
logs/2026-11-15_1100.log     everything the pane showed, with header and footer
logs/2026-11-15_1100.txt     clean text snapshot, written by stop
```

Machines can be grouped in subdirs, e.g. by customer: [docs/configuration.md](docs/configuration.md#log-dirs).

On the target machine, the pair shell keeps its own history in `~/.tmux-pair_history`; it never touches
your `~/.bash_history`.

## Config

Optional, in `~/.config/tmux-pair/config.edn`. The keys you are most likely to change:

```clojure
{:base-dir "~/servers"                                ; where the logs go
 :timeout  120                                        ; send --wait default, seconds
 :hosts    {"local" {:connect ["bash" "-c" "{shell}"]}}}  ; per host: what the pane runs
```

The `"local"` entry pairs on your own machine, without ssh: `tmux-pair start local`. Useful when the agent
needs `sudo` (you type the password in the pane) or a long-running job.

All keys, per-host settings and pairing with the local machine: [docs/configuration.md](docs/configuration.md).

## Completion

Bash completion needs a clone of this repo and bash-completion:

```
git clone https://github.com/aadrian/tmux-pair.git && cd tmux-pair
bbin install . --as tmux-pair     # optional: run this clone's code
bb install-completion
```

It completes subcommands, options, the running sessions' hosts (`send`, `read`, `stop`) and, for `start`, the
`Host` aliases in `~/.ssh/config` (not `Include`d files). Without bash-completion, source
`completions/tmux-pair.bash` from `~/.bashrc`.

## Known limits

- With a connect command without `{shell}` (see [docs/configuration.md](docs/configuration.md)), the remote
  machine's login scripts run in the pane: answer their prompts before the agent sends. `!` is
  history-expanded there, and a command ending in a comment (`ls # x`) hides the `--wait` end marker.
- Single-key answers (e.g. to `[y/n]`) are often not echoed: the log can't show who answered.

## Roadmap

Planned features: [docs/roadmap.md](docs/roadmap.md).

## Development

How it works, tests and design notes: [docs/development.md](docs/development.md).

## License

MIT, see [LICENSE](LICENSE).
