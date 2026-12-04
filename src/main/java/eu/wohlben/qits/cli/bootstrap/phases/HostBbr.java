package eu.wohlben.qits.cli.bootstrap.phases;

import java.util.Arrays;
import java.util.List;

/**
 * <b>The host's TCP congestion control, as one idempotent shell script.</b>
 * <p>
 * A kernel left at its default runs {@code cubic}, and cubic reads every lost packet as congestion:
 * on a route that drops 1–2% it halves its window again and again and a send crawls — measured at
 * 0.4 MB/s, on a route where {@code bbr} moved the same bytes about twenty times faster. BBR models
 * the path's bandwidth and round trip instead of reacting to loss, so a lossy route costs it the
 * lost packets and not the throughput.
 * <p>
 * <b>Set on the HOST, it covers every container.</b> Since Linux 4.15 the setting is per network
 * namespace and a NEW namespace copies init_net's value when it is made, so a host that says
 * {@code bbr} before docker starts hands it to every container docker creates. A container already
 * running keeps the value its namespace was born with until it is recreated; this script never
 * enters a container's namespace to change it.
 * <p>
 * <b>Three things this script does, and the one it only asks about:</b>
 * <ol>
 *   <li>{@code tcp_bbr} in {@code /etc/modules-load.d/}, so the module is there at boot;
 *   <li>{@code net.ipv4.tcp_congestion_control=bbr} in {@code /etc/sysctl.d/}, which
 *       {@code systemd-sysctl} applies at sysinit — before {@code docker.service} starts;
 *   <li>the same value on the RUNNING host, with {@code sysctl -w}, so this boot has it too;
 *   <li>and every OTHER sysctl file applied after ours that spells a congestion control other
 *       than bbr, which is named and never edited: it is a person's decision about this machine,
 *       and it would put cubic back at the next reboot. A file that sorts before ours is
 *       overridden by it and is not named.
 * </ol>
 * {@code net.core.default_qdisc} is left alone: BBR paces in TCP itself since Linux 4.13, so it
 * does not need {@code fq} underneath it.
 * <p>
 * <b>Everything here is written only when it differs</b>, so a rerun is quiet. A kernel with no
 * BBR at all — no module and none built in — is said once and nothing is written for it.
 * <p>
 * It runs in the HOST's namespaces through the same throwaway privileged helper {@link HostOomd}
 * uses, and for the same reason: one process crossing that seam is one thing to read in the run log.
 */
final class HostBbr {

    private HostBbr() {
    }

    /** What every line this script means to be read by carries, so the noise sorts itself out. */
    static final String MARKER = "qits-bbr:";

    /** The module file this program owns. */
    static final String MODULES_FILE = "/etc/modules-load.d/qits-bbr.conf";

    /** The sysctl file this program owns — the one file the conflict scan never names. */
    static final String SYSCTL_FILE = "/etc/sysctl.d/90-qits-bbr.conf";

    /**
     * Every place {@code systemd-sysctl} or {@code sysctl --system} reads a setting from. A
     * congestion control spelled in any of them is somebody's, so it is reported and left.
     */
    static final List<String> SYSCTL_SOURCES = List.of("/etc/sysctl.conf", "/etc/sysctl.d/*.conf",
            "/run/sysctl.d/*.conf", "/usr/local/lib/sysctl.d/*.conf", "/usr/lib/sysctl.d/*.conf",
            "/lib/sysctl.d/*.conf");

    /**
     * The whole act: load, write, apply, scan, and then ASK the kernel what it now runs. The
     * verdict line is the last thing printed and the only thing the phase decides on — the live
     * value is read back off {@code /proc}, not assumed from a {@code sysctl -w} that said nothing.
     */
    static String script() {
        return """
                set -u
                say() { echo "%MARKER% $*"; }
                live() { cat /proc/sys/net/ipv4/tcp_congestion_control 2>/dev/null; }

                # The module first: nothing below means anything on a kernel that has no bbr. A
                # kernel with it built in has no module to load, so the answer is the kernel's own
                # list rather than modprobe's exit.
                if ! modprobe tcp_bbr 2>/dev/null \\
                   && ! grep -qw bbr /proc/sys/net/ipv4/tcp_available_congestion_control \\
                        2>/dev/null; then
                  say "modprobe tcp_bbr failed and this kernel offers no bbr — nothing written"
                  say "state available=no live=$(live) conflict="
                  exit 0
                fi

                write() {
                  path=$1
                  mkdir -p "$(dirname "$path")"
                  cat > "$path.qits-new"
                  if [ -f "$path" ] && cmp -s "$path.qits-new" "$path"; then
                    rm -f "$path.qits-new"
                  else
                    mv "$path.qits-new" "$path"
                    say "wrote $path"
                  fi
                }

                write %MODULES_FILE% <<'EOF'
                # Written by the qits bootstrap. BBR's module, loaded at boot so the sysctl
                # below finds it.
                tcp_bbr
                EOF

                write %SYSCTL_FILE% <<'EOF'
                # Written by the qits bootstrap. BBR survives route loss where cubic collapses,
                # and systemd-sysctl applies this before docker starts, so every container's
                # network namespace is born with it.
                net.ipv4.tcp_congestion_control=bbr
                EOF

                # The running host. A container already up keeps its namespace's value until it
                # is recreated — this never reaches into one.
                sysctl -w net.ipv4.tcp_congestion_control=bbr >/dev/null 2>&1 \\
                  || say "sysctl -w net.ipv4.tcp_congestion_control=bbr failed"

                # Any OTHER file that spells a congestion control AFTER ours is a person's, and is
                # named, never edited. systemd-sysctl applies files in basename order, so one that
                # sorts before %SYSCTL_NAME% is overridden by ours and is no conflict; sysctl.conf
                # itself comes last under procps. Dot or slash, spaces around '=', a leading '-' —
                # sysctl.d accepts all of them. A symlink is followed and counted once —
                # /etc/sysctl.d/99-sysctl.conf is /etc/sysctl.conf, and /lib is /usr/lib on a
                # merged-usr host.
                key='^[[:space:]]*-\\{0,1\\}net[./]ipv4[./]tcp_congestion_control'
                val='\\([^[:space:]#;]*\\)'
                conflict=
                seen=
                for f in %SYSCTL_SOURCES%; do
                  [ -f "$f" ] || continue
                  real=$(readlink -f "$f" 2>/dev/null || echo "$f")
                  [ "$real" = %SYSCTL_FILE% ] && continue
                  if [ "$f" != /etc/sysctl.conf ]; then
                    name=$(basename "$f")
                    [ "$(printf '%s\\n%s\\n' "$name" %SYSCTL_NAME% | LC_ALL=C sort | tail -n 1)" \\
                      = "$name" ] || continue
                  fi
                  case ",$seen," in *",$real,"*) continue ;; esac
                  seen="$seen,$real"
                  value=$(sed -n "s|$key[[:space:]]*=[[:space:]]*$val.*|\\1|p" "$f" 2>/dev/null \\
                    | tail -n 1)
                  if [ -n "$value" ] && [ "$value" != bbr ]; then
                    say "$real sets net.ipv4.tcp_congestion_control=$value — named, not edited"
                    conflict="${conflict:+$conflict,}$real"
                  fi
                done

                # THE VERDICT IS THE KERNEL'S OWN ANSWER, not a summary of what was attempted.
                say "state available=yes live=$(live) conflict=$conflict"
                """
                .replace("%MARKER%", MARKER)
                .replace("%MODULES_FILE%", MODULES_FILE)
                .replace("%SYSCTL_FILE%", SYSCTL_FILE)
                .replace("%SYSCTL_NAME%", SYSCTL_FILE.substring(SYSCTL_FILE.lastIndexOf('/') + 1))
                .replace("%SYSCTL_SOURCES%", String.join(" ", SYSCTL_SOURCES));
    }

    /**
     * What the host answered, read back off the script's own verdict line.
     *
     * @param available whether this kernel offers bbr at all, module or built in
     * @param live      the congestion control the host runs now — {@code bbr} when it took
     * @param conflicts every other sysctl file that spells a congestion control other than bbr
     */
    record State(boolean available, String live, List<String> conflicts) {

        /** BBR live on the host, and nothing on disk that puts cubic back at the next reboot. */
        boolean complete() {
            return available && "bbr".equals(live) && conflicts.isEmpty();
        }

        /** The one line the run's header carries, and the first half of any warning. */
        String describe() {
            if (!available) {
                return "this kernel offers no bbr (live " + (live.isBlank() ? "unknown" : live)
                        + ")";
            }
            return "congestion control " + (live.isBlank() ? "unknown" : live)
                    + (conflicts.isEmpty() ? "" : ", also set in " + String.join(", ", conflicts));
        }
    }

    /**
     * The verdict, out of everything the helper printed. The LAST marked state line wins, as
     * {@link HostOomd#read}'s does: a rerun of the helper inside one phase would otherwise be judged
     * on its first answer.
     */
    static State read(List<String> output) {
        String line = output.stream()
                .filter(text -> text.contains(MARKER + " state "))
                .reduce((first, last) -> last)
                .orElse("");
        String conflict = field(line, "conflict");
        List<String> conflicts = conflict.isBlank() ? List.of()
                : Arrays.stream(conflict.split(",")).map(String::trim)
                        .filter(path -> !path.isEmpty()).toList();
        return new State("yes".equals(field(line, "available")), field(line, "live"), conflicts);
    }

    /**
     * One {@code key=value} out of the verdict. {@code conflict} is last on the line and reads to
     * the end; every other key stops at the next space.
     */
    private static String field(String line, String key) {
        int at = line.indexOf(" " + key + "=");
        if (at < 0) {
            return "";
        }
        String rest = line.substring(at + key.length() + 2);
        if ("conflict".equals(key)) {
            return rest.trim();
        }
        int space = rest.indexOf(' ');
        return (space < 0 ? rest : rest.substring(0, space)).trim();
    }
}
