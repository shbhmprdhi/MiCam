#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(pwd -P)"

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

write_and_scan_bundle() {
  local out_path="$1"
  local title="$2"
  local include_tree="$3"
  shift 3
  local -a bundle_files=("$@")

  rm -f "${out_path}"

  {
    echo "================================================================================"
    echo "${title}"
    echo "Commit SHA: ${COMMIT_SHA}"
    echo "Ref:        ${BRANCH_REF}"
    echo "Generated:  ${TIMESTAMP_UTC}"
    if [ "${include_tree}" = "true" ]; then
      echo "Tree Count: ${#REPO_TREE[@]}"
    fi
    echo "File Count: ${#bundle_files[@]}"
    echo "================================================================================"
    echo ""
    if [ "${include_tree}" = "true" ]; then
      echo "=== TRACKED REPO FILE TREE (NAMES ONLY) ==="
      for tf in "${REPO_TREE[@]}"; do
        echo "${tf}"
      done
      echo ""
    fi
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

  local bytes lines
  bytes="$(wc -c < "${out_path}" | tr -d ' ')"
  lines="$(wc -l < "${out_path}" | tr -d ' ')"
  echo "Built ${out_path} (${#bundle_files[@]} files, ${lines} lines, ${bytes} bytes) — secret scan clean."
}

if [ "${MODE}" = "single" ]; then
  OUT_REAL="$(assert_outside_repo "${TARGET_ARG}")"
  write_and_scan_bundle "${OUT_REAL}" "CHOWKIDAAR CONTEXT BUNDLE" "true" "${SORTED_FILES[@]}"
  exit 0
fi

# Split mode: write 4 compact leak-checked .txt bundles into TARGET_DIR
mkdir -p "${TARGET_ARG}"
OUT_DIR_REAL="$(cd "${TARGET_ARG}" && pwd -P)"
case "${OUT_DIR_REAL}" in
  "${REPO_ROOT}"|"${REPO_ROOT}/"*)
    echo "::error::Refusing to write split context bundles inside the repository workspace: ${OUT_DIR_REAL}" >&2
    exit 1
    ;;
esac

declare -a BUCKET_01=() # protocol, stream, media, rdt, network
declare -a BUCKET_02=() # MainActivity, QuickPipActivity, ui
declare -a BUCKET_03=() # MiCamApp, data, ai, background, labs, logging, telegram, updater, feature
declare -a BUCKET_04=() # config, docs, workflows, manifests, res xml, tests, repo tree

for f in "${SORTED_FILES[@]}"; do
  case "${f}" in
    app/src/main/java/com/example/core/protocol/*|\
    app/src/main/java/com/example/core/stream/*|\
    app/src/main/java/com/example/core/media/*|\
    app/src/main/java/com/example/core/rdt/*|\
    app/src/main/java/com/example/core/network/*)
      BUCKET_01+=("${f}")
      ;;
    app/src/main/java/com/example/MainActivity.kt|\
    app/src/main/java/com/example/QuickPipActivity.kt|\
    app/src/main/java/com/example/ui/*)
      BUCKET_02+=("${f}")
      ;;
    app/src/main/java/com/example/MiCamApp.kt|\
    app/src/main/java/com/example/core/data/*|\
    app/src/main/java/com/example/core/ai/*|\
    app/src/main/java/com/example/core/background/*|\
    app/src/main/java/com/example/core/labs/*|\
    app/src/main/java/com/example/core/logging/*|\
    app/src/main/java/com/example/core/telegram/*|\
    app/src/main/java/com/example/core/updater/*|\
    app/src/main/java/com/example/feature/*)
      BUCKET_03+=("${f}")
      ;;
    *)
      BUCKET_04+=("${f}")
      ;;
  esac
done

P1="$(assert_outside_repo "${OUT_DIR_REAL}/ctx-01-protocol-stream.txt")"
P2="$(assert_outside_repo "${OUT_DIR_REAL}/ctx-02-ui.txt")"
P3="$(assert_outside_repo "${OUT_DIR_REAL}/ctx-03-data-features.txt")"
P4="$(assert_outside_repo "${OUT_DIR_REAL}/ctx-04-config-docs-tests.txt")"

write_and_scan_bundle "${P1}" "CHOWKIDAAR CONTEXT 01 — PROTOCOL, STREAM, MEDIA, RDT, NETWORK" "false" "${BUCKET_01[@]}"
write_and_scan_bundle "${P2}" "CHOWKIDAAR CONTEXT 02 — ACTIVITIES & UI" "false" "${BUCKET_02[@]}"
write_and_scan_bundle "${P3}" "CHOWKIDAAR CONTEXT 03 — APP, DATA, CORE SERVICES & FEATURES" "false" "${BUCKET_03[@]}"
write_and_scan_bundle "${P4}" "CHOWKIDAAR CONTEXT 04 — CONFIG, DOCS, WORKFLOWS, RESOURCES, TESTS & TREE" "true" "${BUCKET_04[@]}"
