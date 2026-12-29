# Roadmap

Planned features, not yet built. The order is not fixed, and plans can change.

## Output approval: you decide what the agent gets back

Agent tools ask before they run a command, but not before its output reaches the model. A command's output
can hold tokens, keys or customer data, and often only the output shows that. Planned:

- When a command ends, a popup in the tmux window shows exactly what the agent would get, byte for byte.
- You release it, withhold it (the agent only learns `[withheld, exit 0, 42 lines]`), withhold it with a
  note (e.g. "filter the tokens"), or edit it first.
- Known secret formats (private keys, `password=`/`token=` values, cloud API keys, `Authorization:` headers)
  are redacted before the popup.
- `read` goes through the same gate. No decision within the timeout: withheld.
- On or off per host, e.g. for production servers only.

## Command approval in the tmux window

`send` types the agent's line at the prompt without Enter: you press Enter to run it, edit it first, or
reject it with Ctrl-C. Long or unusual lines are shown formatted in a popup, by the remote bash's own parser,
so the view can't differ from what runs.

## Readable file transfer: `tmux-pair put`

`tmux-pair put <host> <local-file> <remote-path>` writes a file through the pane, so its content is visible
in the pane and the log, then compares checksums. `send` then refuses encoded payloads (base64, hex,
`printf` escapes), which today are the agent's way around the one-line limit and can't be read.

## Second-model check of every line

Every line `send` gets is checked by a second model, independent of the agent, before it reaches the pane:
encoded or obfuscated content, changes during a read-only session, destructive commands, downloads piped
into a shell. A flagged line waits for your release.

## Hint for prompts outside the pane

Application firewalls such as Little Snitch (macOS) or OpenSnitch (Linux) stop a command's network access
until someone confirms a dialog on the remote machine's screen; in the pane the command just hangs.
`send --wait` will say so after a few seconds without output.

## zsh completion

zsh completion next to bash, and `tmux-pair completion bash|zsh` to print either script, so a bbin install
needs no clone.
