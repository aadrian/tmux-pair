# Development

## How it works

- The shared object is one tmux pane. You and the agent type into the same shell, so both see the same state
  (cwd, environment, sudo timestamp, running program).
- tmux-pair is a short-lived CLI, not a daemon. All state that must outlive a call is in tmux user options on
  the pair session (`@pair-host`, `@pair-log`, `@pair-mode`, ...) or in the log files. It dies with the
  session; there is nothing to clean up.
- Who typed what is recorded in-band: every line the agent sends ends with a shell comment
  `# [<agent> <id8>]` (e.g. `# [claude 4c61d2db]`). It lands in the pane, the log and the pair shell's history at once, in the right order
  relative to the output.
- The pane runs a clean bash 5 (no rc files, no history expansion, its own history file
  `~/.tmux-pair_history`; it never touches `~/.bash_history`) whose prompt emits OSC 133 marks. tmux
  tracks them: `--wait` sends the line and waits for tmux's `pane-command-finished` event in one tmux call,
  then takes the output between the command's prompt line and the next one. Shells without OSC 133 get the
  older `printf` markers instead.
- The shell command line (`{shell}`, `shell-cmd`) runs under the target's login shell, so it is POSIX sh
  syntax. It puts Homebrew on the PATH where it exists, refuses without bash 5, then starts
  `bash --noprofile --norc +H -i`. Without rc files the target's login scripts can't show prompts that would
  read the agent's keys; `+H` turns off `!` history expansion. The history is appended at every prompt, with
  timestamps, never truncated.
- `send`'s refusals come from tmux state: attached clients, `pane_in_mode` (copy mode), `pane_dead`,
  `pane_command_running` (set by the OSC 133 marks), and the cursor position against the prompt (text at the
  prompt). Control characters are refused before anything is sent. In OSC 133 mode, `--wait` compares the
  line the pane ran with the line sent and reports a difference at once.
- `start` on a dead pane (ssh exited) respawns it with the connect command: same pane, scrollback and log, a
  `reconnect` line in `sessions.md`.

```
your terminal ── tmux attach ─┐
                              ▼
                  local tmux server: session pair-<host>
                    one pane, running ssh <host> ──► clean bash on the target
                              ▲      │
agent ── tmux-pair send ──────┘      └─ pipe-pane ──► <base-dir>/[<group>/]<host>/logs/<time>.log
      ◄─ send --wait / read: capture-pane
```

## What it guarantees

Guaranteed, for every line sent with `tmux-pair send`:

- It runs in the pane you see, the real shell, not a separate view that could differ from it.
- It carries the sender's tag, in the pane, the log and the pair shell's history, in order with the output.
- It is in the log with its output; the log also records who joined and when a terminal attached or detached.

`send` refuses, with the reason, when the line could run unseen or differ from what was sent:

- nobody is attached to the pair session (nobody watching; config `:require-attached`);
- a command is still running in the pane, yours or the agent's (`--force` overrides this one only);
- text is at the prompt (the agent's line would join it);
- the line contains a tab or another control character (the shell would act on it as a key);
- the pane is in copy mode, ssh has exited, or the shell has not shown its first prompt yet (ssh may still
  be asking for a password).

If the pane runs a different line than the one sent (changed on the way, e.g. by an inputrc macro),
`--wait` says so at once.

Closing the obvious bypass: deny direct remote access in the agent's own permission settings. Claude Code, in
`.claude/settings.json`:

```json
{"permissions": {"deny": ["Bash(ssh *)", "Bash(scp *)", "Bash(rsync *)", "Bash(tmux *)"]}}
```

`tmux-pair` itself stays allowed (`tmux *` needs the space); it calls tmux and ssh as its own child
processes, not through the agent's shell tool. Such rules match the command text, not the program, so they
stop accidents, not a determined agent.

## Files

- `src/tmux_pair/core.clj`: the whole tool, one namespace. Pure functions (names, tags, wrapper line, marker
  parsing, log header, `sessions.md` lines, config) are separate from the functions that drive tmux.
- `test/tmux_pair/core_test.clj`: unit tests of the pure functions, the bash completion, plus integration
  tests.
- `completions/tmux-pair.bash`: hand-written bash completion. Running hosts come from `tmux-pair ls --hosts`,
  so the `:socket` config and `$TMUX_PAIR_SOCKET` count; `start` hosts from `~/.ssh/config`.
- `docs/`: configuration reference, agent instructions (`agents.md`), roadmap and this file.
- `bb.edn`: tasks (`test`, `lint`, `install-completion`) and the bbin entry point. `deps.edn`: for IDEs and the lint alias only; all dependencies
  are built into Babashka.

## Running the tests

```
bb test    # unit and integration tests, in a bubblewrap sandbox (needs bwrap)
bb lint    # clj-kondo (needs the Clojure CLI)
```

`bb test` runs the tests in a bubblewrap sandbox: `/` read-only, empty tmpfs `$HOME` and `/tmp`, the
project read-only, no network, a clean environment. Tests can't change a file of this machine, and every run
sees the same environment. The test namespace refuses to load outside the sandbox.

Rule: whatever the pane runs (shell, flags, environment) must keep the target home test green: the user's
files in a seeded fake home byte-identical after a full start/send/exit/stop and a kill, the pair history only
appended.

The integration tests start a private tmux server (`tmux -L tmux-pair-test-<pid> -f /dev/null`) and run the
production shell command line locally (`bash -c {shell}`) instead of through ssh, plus a plain bash for the
`printf` marker fallback, through the same config keys a user can set (`:socket`, `:tmux-conf`, `:connect`,
`:hosts`). A control-mode client (`tmux -C attach`) stands in for your terminal. They never touch your tmux
server or a real host. They need tmux 3.8a or newer on the PATH.

The completion tests source the script in `bash --noprofile --norc` with a temporary `$HOME` (its own
`~/.ssh/config`) and a stub `tmux-pair` function, set `COMP_WORDS`/`COMP_CWORD`, and check `COMPREPLY`.

## Local install

```
bbin install . --as tmux-pair
```

A local bbin install runs the code of the working tree, so changes apply without reinstalling.

## tmux version support

Only the current tmux release is supported: `start` refuses tmux older than 3.8a (3.8 crashes the server when
a session with a tree-mode pane is killed, which `stop` does). It checks the running server's `#{version}`,
or `tmux -V` when no server runs. tmux runs only on the local machine; the target's tmux version doesn't
matter. On the target, the pane's shell is bash 5 or newer; no older versions are supported.
