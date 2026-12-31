#!/usr/bin/env bash
set -euo pipefail
umask 077
script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
source_dir=$(CDPATH= cd -- "$script_dir/.." && pwd -P)
port=8787 prefix=/srv/acp service_user=acp agy_override= codebuddy_override= token_file= dry=0 rotate=0
usage() { echo 'Usage: install-bridge.sh [--dry-run] [--port PORT] [--prefix DIR] [--user USER] [--agy-bin PATH] [--codebuddy-bin PATH] [--token-file PATH] [--rotate-token]'; }
while [ "$#" -gt 0 ]; do
  case "$1" in
    --dry-run) dry=1; shift;; --rotate-token) rotate=1; shift;;
    --port|--prefix|--user|--agy-bin|--codebuddy-bin|--token-file)
      [ "$#" -ge 2 ] || { usage >&2; exit 1; }
      case "$1" in --port) port=$2;; --prefix) prefix=$2;; --user) service_user=$2;; --agy-bin) agy_override=$2;; --codebuddy-bin) codebuddy_override=$2;; --token-file) token_file=$2;; esac; shift 2;;
    --help) usage; exit 0;; *) usage >&2; exit 1;;
  esac
done
[[ $port =~ ^[0-9]+$ ]] && (( 10#$port >= 1 && 10#$port <= 65535 )) || { echo 'Invalid port' >&2; exit 1; }
[[ $prefix = /* && $prefix != / && $prefix != *..* && $prefix =~ ^/[a-zA-Z0-9_./-]+$ ]] || { echo 'Prefix must be an absolute, systemd-safe path without spaces or ..' >&2; exit 1; }
prefix=${prefix%/}; token_file=${token_file:-$prefix/bridge/token}
[[ $token_file = /* && $token_file != *..* && $token_file =~ ^/[a-zA-Z0-9_./-]+$ ]] || { echo 'Token file must be an absolute safe path' >&2; exit 1; }
[[ $service_user =~ ^[a-z_][a-z0-9_-]*[$]?$ ]] || { echo 'Invalid user' >&2; exit 1; }
node_bin=$(command -v node || true); [ -n "$node_bin" ] || { echo 'Node.js >=20 is required; install it first.' >&2; exit 1; }
"$node_bin" -e 'if (+process.versions.node.split(".")[0] < 20) process.exit(1)' || { echo 'Node.js >=20 is required; upgrade it first.' >&2; exit 1; }
node_bin=$(command -v "$node_bin")
resolve_bin() { local given=$1 name=$2 result; result=${given:-$(command -v "$name" || true)}; if [ -n "$result" ]; then [[ $result = /* && $result =~ ^/[a-zA-Z0-9_./-]+$ && -x $result ]] || { echo "Invalid executable path for $name" >&2; return 1; }; fi; printf '%s' "$result"; }
agy_bin=$(resolve_bin "$agy_override" agy); codebuddy_bin=$(resolve_bin "$codebuddy_override" codebuddy)
[[ $node_bin = /* && $node_bin =~ ^/[a-zA-Z0-9_./-]+$ ]] || { echo 'Node path must be absolute and systemd-safe' >&2; exit 1; }
[ -n "$agy_bin" ] || echo 'WARNING: agy not found; install it and rerun with --agy-bin before using agy.' >&2
[ -n "$codebuddy_bin" ] || echo 'NOTE: codebuddy not found; its example remains in config.example.json and is omitted from active config.' >&2
echo "Plan: user=$service_user prefix=$prefix port=$port token-file=$token_file node=$node_bin agy=${agy_bin:-missing} codebuddy=${codebuddy_bin:-missing}"
echo 'A dedicated low-privilege user is recommended; an existing user may share its account state.'
if [ "$dry" -eq 1 ]; then
  if [ "$rotate" -eq 1 ]; then echo 'DRY RUN: would rotate the token in the token file and existing config only; restart required.'; else
    echo 'DRY RUN: would create directories, copy bridge files, preserve existing token/config/AGENTS.md, and render /etc/systemd/system/acp-bridge.service; no services started.'
    sed -e "s|__USER__|$service_user|g" -e "s|__PREFIX__|$prefix|g" -e "s|__NODE__|$node_bin|g" -e "s|__PATH__|$(dirname "$node_bin"):$(dirname "${agy_bin:-/usr/bin/agy}"):$(dirname "${codebuddy_bin:-/usr/bin/codebuddy}"):/usr/local/bin:/usr/bin:/bin|g" "$script_dir/acp-bridge.service.template"
  fi
  exit 0
fi
[ "$(id -u)" -eq 0 ] || { echo 'Run as root (or use --dry-run).' >&2; exit 1; }
if [ "$rotate" -eq 1 ]; then
  [ -f "$token_file" ] && [ -f "$prefix/bridge/config.json" ] || { echo 'Existing token and config required for rotation.' >&2; exit 1; }
  id "$service_user" >/dev/null 2>&1 || { echo 'Service user does not exist.' >&2; exit 1; }
else
  id "$service_user" >/dev/null 2>&1 || useradd --system --user-group --home-dir "$prefix" --shell /usr/sbin/nologin "$service_user"
  install -d -m 0750 -o "$service_user" "$prefix" "$prefix/bridge" "$prefix/bridge/src" "$prefix/bridge/deploy" "$prefix/agy-data" "$prefix/workspaces" "$prefix/workspaces/agy" "$prefix/workspaces/codebuddy"
  install -m 0644 -o "$service_user" "$source_dir/package.json" "$source_dir/config.example.json" "$prefix/bridge/"
  for src_file in "$source_dir"/src/*.mjs; do install -m 0644 -o "$service_user" "$src_file" "$prefix/bridge/src/"; done
  install -m 0644 -o "$service_user" "$script_dir/smoke-test.mjs" "$prefix/bridge/deploy/"
  if [ ! -e "$prefix/workspaces/agy/AGENTS.md" ]; then install -m 0640 -o "$service_user" "$script_dir/agy-workspace/AGENTS.md" "$prefix/workspaces/agy/AGENTS.md"; else echo 'Existing AGENTS.md preserved.'; fi
  [ -d "$(dirname "$token_file")" ] || { echo 'Token file parent directory must already exist.' >&2; exit 1; }
fi
[ ! -L "$token_file" ] && [ ! -L "$prefix/bridge/config.json" ] || { echo 'Refusing symlink token or config.' >&2; exit 1; }
if [ -e "$prefix/bridge/config.json" ]; then
  [ -f "$token_file" ] || { echo 'Existing config requires its existing token file; resolve manually.' >&2; exit 1; }
  "$node_bin" --input-type=module - "$prefix/bridge/config.json" "$token_file" <<'NODE'
import fs from 'node:fs';
const config = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
const token = fs.readFileSync(process.argv[3], 'utf8').trim();
if (!/^[a-f0-9]{64}$/.test(token) || !Array.isArray(config.authTokens) || !config.authTokens.includes(token)) throw Error('Existing config and token do not match; resolve manually.');
NODE
fi
generate_token() { if command -v openssl >/dev/null 2>&1; then openssl rand -hex 32; else "$node_bin" -e "console.log(require('crypto').randomBytes(32).toString('hex'))"; fi; }
token_input=$token_file
if [ "$rotate" -eq 1 ]; then
  token_input="${token_file}.new.$$"; (set -o noclobber; generate_token > "$token_input"); chown "$service_user" "$token_input"; chmod 0600 "$token_input"
elif [ ! -e "$token_file" ]; then
  (set -o noclobber; generate_token > "$token_file")
else echo 'Existing token preserved.'; fi
chmod 0600 "$token_file"; chown "$service_user" "$token_file"
export ACP_SETUP_PREFIX="$prefix" ACP_SETUP_PORT="$port" ACP_SETUP_TOKEN_FILE="$token_input" ACP_SETUP_FINAL_TOKEN="$token_file" ACP_SETUP_AGY="$agy_bin" ACP_SETUP_CODEBUDDY="$codebuddy_bin" ACP_SETUP_ROTATE="$rotate"
"$node_bin" --input-type=module <<'NODE'
import fs from 'node:fs';
const p = process.env.ACP_SETUP_PREFIX, file = `${p}/bridge/config.json`, token = fs.readFileSync(process.env.ACP_SETUP_TOKEN_FILE, 'utf8').trim();
if (!/^[a-f0-9]{64}$/.test(token)) throw Error('Token file must contain 64 hexadecimal characters');
let config;
if (fs.existsSync(file)) {
  config = JSON.parse(fs.readFileSync(file, 'utf8'));
  if (process.env.ACP_SETUP_ROTATE !== '1') { if (!Array.isArray(config.authTokens) || !config.authTokens.includes(token)) throw Error('Existing config does not contain the token; resolve manually before starting'); console.log('Existing config preserved; verify its port and agent paths manually.'); process.exit(0); }
  config.authTokens = [token];
} else {
  const agents = [];
  if (process.env.ACP_SETUP_AGY) agents.push({ id: 'agy', name: 'AGY', command: process.env.ACP_SETUP_AGY, args: ['acp', '--app-data-dir', `${p}/agy-data`, '--sandbox'], cwd: `${p}/workspaces/agy`, tags: ['agy'] });
  if (process.env.ACP_SETUP_CODEBUDDY) agents.push({ id: 'codebuddy', name: 'CodeBuddy / WorkBuddy', command: process.env.ACP_SETUP_CODEBUDDY, args: ['--acp'], cwd: `${p}/workspaces/codebuddy`, tags: ['codebuddy', 'workbuddy'] });
  if (!agents.length) throw Error('No installed Agent found; install one and rerun.');
  config = { host: '127.0.0.1', port: Number(process.env.ACP_SETUP_PORT), authTokens: [token], agents };
}
const contents = JSON.stringify(config, null, 2) + '\n';
if (process.env.ACP_SETUP_ROTATE === '1') {
  const staged = `${file}.new.${process.pid}`, oldToken = fs.readFileSync(process.env.ACP_SETUP_FINAL_TOKEN);
  fs.writeFileSync(staged, contents, { mode: 0o600, flag: 'wx' });
  fs.renameSync(process.env.ACP_SETUP_TOKEN_FILE, process.env.ACP_SETUP_FINAL_TOKEN);
  try { fs.renameSync(staged, file); } catch (err) { fs.writeFileSync(process.env.ACP_SETUP_FINAL_TOKEN, oldToken, { mode: 0o600 }); throw err; }
} else fs.writeFileSync(file, contents, { mode: 0o600, flag: 'wx' });
NODE
chown "$service_user" "$prefix/bridge/config.json"; chmod 0600 "$prefix/bridge/config.json"
if [ "$rotate" -eq 1 ]; then echo 'Token rotated. Restart: systemctl restart acp-bridge'; exit 0; fi
service_path="$(dirname "$node_bin"):$(dirname "${agy_bin:-/usr/bin/agy}"):$(dirname "${codebuddy_bin:-/usr/bin/codebuddy}"):/usr/local/bin:/usr/bin:/bin"
sed -e "s|__USER__|$service_user|g" -e "s|__PREFIX__|$prefix|g" -e "s|__NODE__|$node_bin|g" -e "s|__PATH__|$service_path|g" "$script_dir/acp-bridge.service.template" > /etc/systemd/system/acp-bridge.service
echo "1. Login as service user: sudo -H -u $service_user $agy_bin acp --app-data-dir $prefix/agy-data --login"
echo "2. Review $script_dir/cloudflared-ingress.example.yml (or nginx-acp-bridge.conf.example); then systemctl daemon-reload && systemctl enable --now acp-bridge"
echo "3. Smoke: ACP_BRIDGE_TOKEN=\$(sudo cat $token_file) node $prefix/bridge/deploy/smoke-test.mjs --url http://127.0.0.1:$port; rollback: systemctl disable --now acp-bridge"
echo 'Proxy configurations are never modified by this installer. Rollback stops/disables the service and retains its files and data.'
