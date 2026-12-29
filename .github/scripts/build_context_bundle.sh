#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(pwd -P)"
DEFAULT_OUT="${RUNNER_TEMP:-/tmp}/chowkidaar-context.txt"
OUT="${1:-${DEFAULT_OUT}}"

# Refuse to write inside the repository workspace.
OUT_DIR="$(dirname "${OUT}")"
mkdir -p "${OUT_DIR}"
OUT_DIR_REAL="$(cd "${OUT_DIR}" && pwd -P)"
OUT_REAL="${OUT_DIR_REAL}/$(basename "${OUT}")"

case "${OUT_REAL}" in
  "${REPO_ROOT}"|"${REPO_ROOT}/"*)
    echo "::error::Refusing to write context bundle inside the repository workspace: ${OUT_REAL}"
    exit 1
    ;;
esac

rm -f "${OUT_REAL}"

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

{
  echo "================================================================================"
  echo "CHOWKIDAAR CONTEXT BUNDLE"
  echo "Commit SHA: ${COMMIT_SHA}"
  echo "Ref:        ${BRANCH_REF}"
  echo "Generated:  ${TIMESTAMP_UTC}"
  echo "Tree Count: ${#REPO_TREE[@]}"
  echo "File Count: ${#SORTED_FILES[@]}"
  echo "================================================================================"
  echo ""
  echo "=== TRACKED REPO FILE TREE (NAMES ONLY) ==="
  for tf in "${REPO_TREE[@]}"; do
    echo "${tf}"
  done
  echo ""
  echo "=== EMBEDDED FILE INDEX ==="
  for f in "${SORTED_FILES[@]}"; do
    echo "- ${f}"
  done
  echo ""
  for f in "${SORTED_FILES[@]}"; do
    echo "================================================================================"
    echo "FILE: ${f}"
    echo "================================================================================"
    cat "${f}"
    echo ""
  done
} > "${OUT_REAL}"

# Fail-closed secret & PII scan (never prints matched values)
SECRET_PATTERN='(bot[0-9]{7,12}:[A-Za-z0-9_-]{25,}|[0-9]{6,15}:[A-Za-z0-9_-]{30,50}|AIza[0-9A-Za-z_-]{30,}|github_pat_[A-Za-z0-9_]{20,}|ghp_[A-Za-z0-9]{20,}|(serviceToken|ssecurity|passToken)=["'\'']?[A-Za-z0-9+/=_-]{8,}|(^|[^A-Za-z0-9_])(userId=[0-9]{6,}|did=[0-9]{8,})|[A-Z0-9]{5,8}-[0-9]{5,8}-[A-Z0-9]{4,6})'

set +e
grep -Eq "${SECRET_PATTERN}" "${OUT_REAL}"
GREP_STATUS=$?
set -e

if [ "${GREP_STATUS}" -ne 1 ]; then
  rm -f "${OUT_REAL}"
  echo "::error::Potential secret or ID found in chowkidaar-context.txt — upload aborted"
  exit 1
fi

BYTES="$(wc -c < "${OUT_REAL}" | tr -d ' ')"
LINES="$(wc -l < "${OUT_REAL}" | tr -d ' ')"
echo "Built ${OUT_REAL} (${#SORTED_FILES[@]} files, ${LINES} lines, ${BYTES} bytes) — secret scan clean."
