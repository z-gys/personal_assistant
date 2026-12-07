#!/bin/sh
set -eu

base_sha=${1:?Pass the PR base commit SHA}
head_sha=${2:?Pass the PR head commit SHA}
git cat-file -e "$base_sha^{commit}"
git cat-file -e "$head_sha^{commit}"

config_dir=$(mktemp -d)
trap 'rm -rf "$config_dir"' EXIT
printf '[extend]\nuseDefault = true\n' > "$config_dir/gitleaks.toml"

gitleaks git --config="$config_dir/gitleaks.toml" \
    --gitleaks-ignore-path="$config_dir" --ignore-gitleaks-allow \
    --no-banner --verbose --redact=100 \
    --log-opts="--diff-merges=remerge $base_sha..$head_sha" .
