# Invoked by the ship writeShellApplication with the release commands on PATH.
set +x
set +a
set -euo pipefail
usage='Usage: ship VERSION [--keystore PATH]'
if [[ $# == 1 && ( $1 == --help || $1 == -h ) ]]; then
    printf '%s\n' "$usage" '' \
        '  --keystore PATH   Use this signing keystore. Defaults to PEERUNLOCK_KEYSTORE or a prompt.' \
        '' \
        'Confirm the version changes and enter the GitHub token at the hidden prompt.' \
        'Ship tags the release and compares the local and CI builds. Sign locally and confirm publication.'
    exit 0
fi

export GIT_NO_REPLACE_OBJECTS=1
unset token GH_TOKEN GITHUB_TOKEN
trap 'unset token GH_TOKEN GITHUB_TOKEN' EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

die() { echo "$*" >&2; exit 1; }

[[ $# == 1 || ( $# == 3 && $2 == --keystore && -n $3 ) ]] ||
    die "$usage"
[[ $1 != -* ]] || die 'Expected a positional release version.'
[[ -t 0 ]] || die 'ship requires an interactive terminal'
version=$1
key=${3:-${PEERUNLOCK_KEYSTORE:-}}

confirm() {
    local answer
    read -r -p "$1 Type yes to continue: " answer
    [[ $answer == yes ]] || die 'Stopped at your request.'
}

# A retry may have unstaged VERSION changes left by prepare-release.
# It validates their values. Refuse other files, staged changes and mode changes.
check_preparation_tree() {
    local unrelated modes
    unrelated=$(git status --porcelain --untracked-files=all --ignore-submodules=none -- \
        . ':(exclude)VERSION' ':(exclude)VERSION_CODE')
    modes=$(git diff --summary HEAD -- VERSION VERSION_CODE)
    [[ -z $unrelated && -z $modes ]] ||
        die 'Expected a clean checkout apart from unstaged version preparation.'
    git diff --cached --quiet || die 'Review the staged changes before shipping.'
}

check_main() {
    local branch head
    branch=$(git branch --show-current)
    head=$(git rev-parse HEAD)
    [[ $branch == main && $head == "$1" ]] || die 'The reviewed main commit changed.'
}

start=$(git rev-parse HEAD)
check_main "$start"
check_preparation_tree
prepare-release "$version" --ship
check_preparation_tree
diff_args=(--no-ext-diff --no-textconv --no-color --src-prefix=a/ --dst-prefix=b/)
changes=$(git diff "${diff_args[@]}" HEAD -- VERSION VERSION_CODE)
if [[ -n $changes ]]; then
    printf '%s\n' "$changes"
    confirm "Commit these metadata changes and push main?"
    check_main "$start"
    check_preparation_tree
    reviewed=$(git diff "${diff_args[@]}" HEAD -- VERSION VERSION_CODE)
    [[ $reviewed == "$changes" ]] || die 'Version metadata changed during review.'
    git commit --only -m "Prepare v$version" -- VERSION VERSION_CODE
    committed=$(git rev-parse HEAD)
    actual=$(git diff "${diff_args[@]}" "$start" "$committed" --)
    [[ $actual == "$changes" ]] || die 'The commit differs from the reviewed metadata. Inspect it before pushing.'
    start=$committed
fi
check_main "$start"
status=$(git status --porcelain --untracked-files=all --ignore-submodules=none)
[[ -z $status ]] || die 'Expected a clean checkout before pushing main.'
git -c push.followTags=false push origin "$start:refs/heads/main"

if [[ -z $key ]]; then
    IFS= read -r -p 'Production keystore path: ' key
fi
[[ -n $key ]] || die 'A keystore path is required.'
key=$(realpath -m -- "$key")
checkout=$(pwd -P)
[[ $key != "$checkout" && $key != "$checkout/"* && $key != /nix/store && $key != /nix/store/* ]] ||
    die 'Use a private keystore outside the checkout and Nix store.'

IFS= read -rs -p 'Fine-grained GitHub token (hidden): ' token
printf '\n' >&2
[[ -n $token ]] || die 'A GitHub token is required.'
GH_TOKEN=$token release-preflight "$version"
check_main "$start"
release-tag "$version"
GH_TOKEN=$token PEERUNLOCK_KEYSTORE=$key release "$version"
confirm "Publish the verified assets for v$version to peerunlock/peerunlock-android?"
check_main "$start"
GH_TOKEN=$token publish "$version"
