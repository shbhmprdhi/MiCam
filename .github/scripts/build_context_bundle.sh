#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(pwd -P)"

MAX_CHUNK_BYTES="${MAX_CHUNK_BYTES:-175000}"
MAX_CHUNKS="${MAX_CHUNKS:-16}"

MODE="single"
TARGET_ARG=""
if [ "${1:-}" = "--split" ]; then
  MODE="split"
  TARGET_ARG="${2:-${RUNNER_TEMP:-/tmp}}"
else
  TARGET_ARG="${1:-${RUNNER_TEMP:-/tmp}/chowkidaar-context.txt}"
fi

# Ensure output directory exists and refuse to write inside the repository workspace.
assert_outside_repo() {
  local path="$1"
  local dir
  dir="$(dirname "${path}")"
  mkdir -p "${dir}"
  local dir_real
  dir_real="$(cd "${dir}" && pwd -P)"
  local path_real="${dir_real}/$(basename "${path}")"
  case "${path_real}" in
    "${REPO_ROOT}"|"${REPO_ROOT}/"*)
      echo "::error::Refusing to write context bundle inside the repository workspace: ${path_real}" >&2
      exit 1
      ;;
  esac
  printf '%s' "${path_real}"
}

is_excluded() {
  local p="${1#./}"
  local base
  base="$(basename "${p}")"
  local lower_base
  lower_base="$(printf '%s' "${base}" | tr '[:upper:]' '[:lower:]')"

  # Excluded directories
  case "${p}" in
    .git/*|*/.git/*|build/*|*/build/*|.gradle/*|*/.gradle/*|.aistudio/*|*/.aistudio/*|public/assets/*|raw_traces/*|*/raw_traces/*)
      return 0
      ;;
  esac

  # Excluded exact secret/config/report filenames
  case "${base}" in
    .env|.env.local|local.properties|keystore.properties|google-services.json|secrets.*|MiCam_LabReport_*.txt|debug.keystore|debug.keystore.base64)
      return 0
      ;;
  esac

  # Excluded extensions (keystores & binaries)
  case "${lower_base}" in
    *.jks|*.keystore|*.png|*.jpg|*.jpeg|*.webp|*.gif|*.ico|*.svg|*.ttf|*.otf|*.woff|*.woff2|*.jar|*.so|*.tflite|*.mp4|*.pcma|*.db|*.apk|*.aab|*.zip)
      return 0
      ;;
  esac

  return 1
}

declare -a FILES=()
add_file_if_allowed() {
  local p="${1#./}"
  if [ -f "${p}" ] && ! is_excluded "${p}"; then
    FILES+=("${p}")
  fi
}

# Root files (when present)
for f in \
  AGENTS.md \
  GEMINI.md \
  README.md \
  SECURITY.md \
  settings.gradle.kts \
  build.gradle.kts \
  gradle.properties \
  .gitignore \
  .env.example \
  metadata.json \
  app/build.gradle.kts \
  app/proguard-rules.pro \
  gradle/libs.versions.toml \
  gradle/wrapper/gradle-wrapper.properties \
  app/src/main/AndroidManifest.xml \
  app/src/perf/AndroidManifest.xml; do
  add_file_if_allowed "${f}"
done

# Workflows
if [ -d .github/workflows ]; then
  while IFS= read -r f; do
    [ -n "${f}" ] && add_file_if_allowed "${f}"
  done < <(find .github/workflows -maxdepth 1 -type f -name '*.yml' | LC_ALL=C sort)
fi

# Docs
if [ -d docs ]; then
  while IFS= read -r f; do
    [ -n "${f}" ] && add_file_if_allowed "${f}"
  done < <(find docs -type f -name '*.md' | LC_ALL=C sort)
fi

# All Kotlin source & tests
for dir_glob in app/src/main/java app/src/test app/src/androidTest; do
  if [ -d "${dir_glob}" ]; then
    while IFS= read -r f; do
      [ -n "${f}" ] && add_file_if_allowed "${f}"
    done < <(find "${dir_glob}" -type f -name '*.kt' | LC_ALL=C sort)
  fi
done

# Test resources
if [ -d app/src/test/resources ]; then
  while IFS= read -r f; do
    [ -n "${f}" ] && add_file_if_allowed "${f}"
  done < <(find app/src/test/resources -type f | LC_ALL=C sort)
fi

# All XML resources
if [ -d app/src/main/res ]; then
  while IFS= read -r f; do
    [ -n "${f}" ] && add_file_if_allowed "${f}"
  done < <(find app/src/main/res -type f -name '*.xml' | LC_ALL=C sort)
fi

mapfile -t SORTED_FILES < <(printf '%s\n' "${FILES[@]}" | LC_ALL=C sort -u)

# Full sorted tracked repo file tree (names only)
declare -a REPO_TREE=()
if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then
  while IFS= read -r tf; do
    [ -n "${tf}" ] && REPO_TREE+=("${tf}")
  done < <(git ls-files | LC_ALL=C sort)
else
  while IFS= read -r tf; do
    tf="${tf#./}"
    if [ -n "${tf}" ]; then
      REPO_TREE+=("${tf}")
    fi
  done < <(find . \
    -path './.git' -prune -o \
    -path './.gradle' -prune -o \
    -path './build' -prune -o \
    -path './app/build' -prune -o \
    -path './.aistudio' -prune -o \
    -type f -print | LC_ALL=C sort)
fi

COMMIT_SHA="${GITHUB_SHA:-$(git rev-parse HEAD 2>/dev/null || echo unknown)}"
BRANCH_REF="${GITHUB_REF:-$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)}"
TIMESTAMP_UTC="$(date -u '+%Y-%m-%dT%H:%M:%SZ')"

# Fail-closed secret & PII scan (never prints matched values)
SECRET_PATTERN='(bot[0-9]{7,12}:[A-Za-z0-9_-]{25,}|[0-9]{6,15}:[A-Za-z0-9_-]{30,50}|AIza[0-9A-Za-z_-]{30,}|github_pat_[A-Za-z0-9_]{20,}|ghp_[A-Za-z0-9]{20,}|(serviceToken|ssecurity|passToken)=["'\'']?[A-Za-z0-9+/=_-]{8,}|(^|[^A-Za-z0-9_])(userId=[0-9]{6,}|did=[0-9]{8,})|[A-Z0-9]{5,8}-[0-9]{5,8}-[A-Z0-9]{4,6})'

write_and_scan_single() {
  local out_path="$1"
  local title="$2"
  shift 2
  local -a bundle_files=("$@")

  rm -f "${out_path}"

  {
    echo "================================================================================"
    echo "${title}"
    echo "Commit SHA: ${COMMIT_SHA}"
    echo "Ref:        ${BRANCH_REF}"
    echo "Generated:  ${TIMESTAMP_UTC}"
    echo "Tree Count: ${#REPO_TREE[@]}"
    echo "File Count: ${#bundle_files[@]}"
    echo "================================================================================"
    echo ""
    echo "=== TRACKED REPO FILE TREE (NAMES ONLY) ==="
    for tf in "${REPO_TREE[@]}"; do
      echo "${tf}"
    done
    echo ""
    echo "=== EMBEDDED FILE INDEX ==="
    for f in "${bundle_files[@]}"; do
      echo "- ${f}"
    done
    echo ""
    for f in "${bundle_files[@]}"; do
      echo "================================================================================"
      echo "FILE: ${f}"
      echo "================================================================================"
      cat "${f}"
      echo ""
    done
  } > "${out_path}"

  set +e
  grep -Eq "${SECRET_PATTERN}" "${out_path}"
  local grep_status=$?
  set -e

  if [ "${grep_status}" -ne 1 ]; then
    rm -f "${out_path}"
    echo "::error::Potential secret or ID found in $(basename "${out_path}") — upload aborted" >&2
    exit 1
  fi

  local bytes lines kb
  bytes="$(wc -c < "${out_path}" | tr -d ' ')"
  lines="$(wc -l < "${out_path}" | tr -d ' ')"
  kb="$(awk -v b="${bytes}" 'BEGIN { printf "%.1f", b/1024 }')"
  echo "Built ${out_path} (${#bundle_files[@]} files, ${lines} lines, ${kb} KB) — secret scan clean."
}

if [ "${MODE}" = "single" ]; then
  OUT_REAL="$(assert_outside_repo "${TARGET_ARG}")"
  write_and_scan_single "${OUT_REAL}" "MICAM CONTEXT BUNDLE" "${SORTED_FILES[@]}"
  exit 0
fi

# Split mode: whole-file, byte-capped auto-chunking into ctx-part-01.txt .. ctx-part-16.txt
mkdir -p "${TARGET_ARG}"
OUT_DIR_REAL="$(cd "${TARGET_ARG}" && pwd -P)"
case "${OUT_DIR_REAL}" in
  "${REPO_ROOT}"|"${REPO_ROOT}/"*)
    echo "::error::Refusing to write split context bundles inside the repository workspace: ${OUT_DIR_REAL}" >&2
    exit 1
    ;;
esac

# Remove any stale ctx-*.txt chunks in the target directory
rm -f "${OUT_DIR_REAL}"/ctx-*.txt

# Write metadata lists to temp files (outside repo) for reliable Python chunk packing
LIST_DIR="$(mktemp -d "${OUT_DIR_REAL}/.ctx_meta.XXXXXX")"
trap 'rm -rf "${LIST_DIR}"' EXIT
printf '%s\n' "${SORTED_FILES[@]}" > "${LIST_DIR}/files.txt"
printf '%s\n' "${REPO_TREE[@]}" > "${LIST_DIR}/tree.txt"

OUT_DIR_REAL="${OUT_DIR_REAL}" \
LIST_DIR="${LIST_DIR}" \
MAX_CHUNK_BYTES="${MAX_CHUNK_BYTES}" \
MAX_CHUNKS="${MAX_CHUNKS}" \
COMMIT_SHA="${COMMIT_SHA}" \
BRANCH_REF="${BRANCH_REF}" \
TIMESTAMP_UTC="${TIMESTAMP_UTC}" \
python3 - <<'PY'
import os, sys

out_dir = os.environ["OUT_DIR_REAL"]
list_dir = os.environ["LIST_DIR"]
max_bytes = int(os.environ["MAX_CHUNK_BYTES"])
max_chunks = int(os.environ["MAX_CHUNKS"])
commit_sha = os.environ["COMMIT_SHA"]
branch_ref = os.environ["BRANCH_REF"]
ts_utc = os.environ["TIMESTAMP_UTC"]

with open(os.path.join(list_dir, "files.txt"), "r", encoding="utf-8") as f:
    sorted_files = [line.strip() for line in f if line.strip()]
with open(os.path.join(list_dir, "tree.txt"), "r", encoding="utf-8") as f:
    repo_tree = [line.strip() for line in f if line.strip()]

def file_block(path):
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        body = f.read()
    if body and not body.endswith("\n"):
        body += "\n"
    header = (
        "=" * 80 + "\n"
        f"FILE: {path}\n"
        + "=" * 80 + "\n"
    )
    return (header + body + "\n").encode("utf-8")

blocks = [(p, file_block(p)) for p in sorted_files]

# Reserve header + full repo tree + chunk map inside ctx-part-01.txt
est_map_bytes = sum(len(f"- {p} -> ctx-part-99.txt\n".encode("utf-8")) for p in sorted_files)
part1_tree_text = (
    "=== TRACKED REPO FILE TREE (NAMES ONLY) ===\n"
    + "\n".join(repo_tree)
    + "\n\n"
)
part1_preamble_bytes = (
    len(part1_tree_text.encode("utf-8"))
    + est_map_bytes
    + 1200  # header + section markers margin
)

# First pass: pack whole files sequentially respecting max_bytes
chunks = []  # list of lists of (path, block_bytes)
current = []
current_bytes = part1_preamble_bytes if len(chunks) == 0 else 600
is_first = True

for p, blk in blocks:
    b_len = len(blk)
    if b_len > max_bytes:
        print(f"WARNING: single file exceeds {max_bytes} bytes ({b_len / 1024.0:.1f} KB): {p} (placed alone)", file=sys.stderr)
        if current:
            chunks.append(current)
            current = []
            is_first = False
            current_bytes = 600
        chunks.append([(p, blk)])
        is_first = False
        current_bytes = 600
        continue

    if current and (current_bytes + b_len > max_bytes):
        chunks.append(current)
        current = []
        is_first = False
        current_bytes = 600

    # If part 1's preamble alone leaves no room for even the first normal file, let part 1 be index+tree
    if is_first and not current and (part1_preamble_bytes + b_len > max_bytes):
        chunks.append([])
        is_first = False
        current_bytes = 600

    current.append((p, blk))
    current_bytes += b_len

if current or not chunks:
    chunks.append(current)

if len(chunks) > max_chunks:
    print(f"::error::Generated {len(chunks)} chunks which exceeds MAX_CHUNKS={max_chunks}. Increase MAX_CHUNK_BYTES or split workflow slots.", file=sys.stderr)
    sys.exit(1)

# Build exact chunk map
chunk_names = [f"ctx-part-{i:02d}.txt" for i in range(1, len(chunks) + 1)]
map_lines = ["=== CHUNK MAP ==="]
for cname, citems in zip(chunk_names, chunks):
    for p, _ in citems:
        map_lines.append(f"- {p} -> {cname}")
chunk_map_text = "\n".join(map_lines) + "\n\n"

# Write each chunk
for idx, (cname, citems) in enumerate(zip(chunk_names, chunks), start=1):
    out_path = os.path.join(out_dir, cname)
    with open(out_path, "wb") as out:
        hdr = (
            "=" * 80 + "\n"
            f"MICAM CONTEXT BUNDLE — PART {idx:02d}/{len(chunks):02d} ({cname})\n"
            f"Commit SHA: {commit_sha}\n"
            f"Ref:        {branch_ref}\n"
            f"Generated:  {ts_utc}\n"
            f"Chunk Cap:  {max_bytes} bytes\n"
            f"File Count: {len(citems)}\n"
            + (f"Tree Count: {len(repo_tree)}\n" if idx == 1 else "")
            + "=" * 80 + "\n\n"
        )
        out.write(hdr.encode("utf-8"))
        if idx == 1:
            out.write(part1_tree_text.encode("utf-8"))
            out.write(chunk_map_text.encode("utf-8"))
        else:
            idx_block = "=== EMBEDDED FILE INDEX ===\n" + "\n".join(f"- {p}" for p, _ in citems) + "\n\n"
            out.write(idx_block.encode("utf-8"))
        for _, blk in citems:
            out.write(blk)

with open(os.path.join(list_dir, "chunks.txt"), "w", encoding="utf-8") as f:
    f.write("\n".join(chunk_names) + "\n")
PY

mapfile -t CHUNK_NAMES < "${LIST_DIR}/chunks.txt"

# Fail-closed secret & PII scan on every generated chunk (delete ALL chunks on any hit)
for cname in "${CHUNK_NAMES[@]}"; do
  cpath="${OUT_DIR_REAL}/${cname}"
  set +e
  grep -Eq "${SECRET_PATTERN}" "${cpath}"
  grep_status=$?
  set -e
  if [ "${grep_status}" -ne 1 ]; then
    for del_name in "${CHUNK_NAMES[@]}"; do
      rm -f "${OUT_DIR_REAL}/${del_name}"
    done
    echo "::error::Potential secret or ID found in ${cname} — all chunks deleted and upload aborted" >&2
    exit 1
  fi
done

for cname in "${CHUNK_NAMES[@]}"; do
  cpath="${OUT_DIR_REAL}/${cname}"
  bytes="$(wc -c < "${cpath}" | tr -d ' ')"
  lines="$(wc -l < "${cpath}" | tr -d ' ')"
  kb="$(awk -v b="${bytes}" 'BEGIN { printf "%.1f", b/1024 }')"
  echo "Built ${cname} (${lines} lines, ${kb} KB) — secret scan clean."
done

CHUNK_CSV="$(IFS=,; echo "${CHUNK_NAMES[*]}")"
if [ -n "${GITHUB_OUTPUT:-}" ]; then
  {
    echo "files=${CHUNK_CSV}"
    echo "count=${#CHUNK_NAMES[@]}"
  } >> "${GITHUB_OUTPUT}"
fi
echo "Total split chunks: ${#CHUNK_NAMES[@]} (${CHUNK_CSV})"
