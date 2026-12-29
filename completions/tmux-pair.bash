# Bash completion for tmux-pair. Install: `bb install-completion` (symlink into bash-completion's user dir),
# or source this file from ~/.bashrc.

# Host aliases from ~/.ssh/config: `Host` lines, without patterns (`*`, `?`, `!`) and names tmux-pair rejects.
_tmux_pair_ssh_hosts() {
    local f=$HOME/.ssh/config h
    local -a w
    [[ -r $f ]] || return 0
    while read -ra w; do
        [[ ${w[0],,} == host ]] || continue
        for h in "${w[@]:1}"; do
            [[ $h =~ ^[A-Za-z0-9][A-Za-z0-9._-]*$ ]] && printf '%s\n' "$h"
        done
    done <"$f"
}

_tmux_pair() {
    local cur=${COMP_WORDS[COMP_CWORD]} prev=${COMP_WORDS[COMP_CWORD - 1]} cmd=${COMP_WORDS[1]}
    local i n=0 opts running
    COMPREPLY=()
    if ((COMP_CWORD == 1)); then
        if [[ $cur == -* ]]; then opts='-h --help -v --version'; else opts='start send read stop ls'; fi
        mapfile -t COMPREPLY < <(compgen -W "$opts" -- "$cur")
        return 0
    fi
    # Option values are not completed.
    case $prev in --timeout | --lines | --agent) return 0 ;; esac
    if [[ $cur == -* ]]; then
        case $cmd in
            send) opts='--wait --timeout --force --agent' ;;
            read) opts='--lines' ;;
            ls) opts='--hosts' ;;
        esac
        mapfile -t COMPREPLY < <(compgen -W "$opts --help" -- "$cur")
        return 0
    fi
    # Only the first argument after the subcommand is a host; skip options and their values.
    for ((i = 2; i < COMP_CWORD; i++)); do
        case ${COMP_WORDS[i]} in
            --timeout | --lines | --agent) ((i++)) ;;
            -*) ;;
            *) ((n++)) ;;
        esac
    done
    ((n == 0)) || return 0
    # The tool itself lists the running hosts, so the :socket config and $TMUX_PAIR_SOCKET count.
    running=$(tmux-pair ls --hosts 2>/dev/null)
    case $cmd in
        send | read | stop)
            mapfile -t COMPREPLY < <(compgen -W "$running" -- "$cur")
            ;;
        start)
            mapfile -t COMPREPLY < <(compgen -W "$(_tmux_pair_ssh_hosts | grep -vxF -f <(printf '%s\n' "$running"))" -- "$cur")
            ;;
    esac
    return 0
}

complete -F _tmux_pair tmux-pair
