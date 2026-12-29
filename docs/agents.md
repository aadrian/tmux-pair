
## Remote machines: tmux-pair

Run commands on remote machines only through tmux-pair, never with `ssh host 'cmd'`, scp or rsync: the user
watches the pane, and the session is logged.

- The user starts and stops pair sessions. Don't run `tmux-pair start` or `stop` unless asked.
- `tmux-pair ls` lists the running sessions.
- `tmux-pair send <host> '<command>' --wait` runs one line and prints its output; a non-zero exit shows as
  `[exit n]`.
- One readable line per send: no encoded payloads (base64 and the like), no hiding output.
- If `--wait` reports a password prompt or a yes/no question, the user answers it in the pane. Don't ask
  for the answer; wait, then `tmux-pair read <host>`.
- A command that outlasts `--timeout` keeps running; check it with `tmux-pair read <host>`.
- If `send` refuses, tell the user the reason instead of working around it.
- If `send` asks for an identity, add `--agent <your-name>:<your-session-id>`.
