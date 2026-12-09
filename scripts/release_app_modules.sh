#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."
repo=${GITHUB_REPOSITORY:-ThenGB/pixelos17-muyu-fixes}
revision=$(git rev-parse HEAD)
branch=module-updates
modules=(muyu-mi-canvas muyu-wps-pc)
assets=()
version_codes=()
versions=()
for module in "${modules[@]}"; do
    properties="modules/$module/module.prop"
    id=$(sed -n 's/^id=//p' "$properties")
    version=$(sed -n 's/^version=//p' "$properties")
    versions+=("$version")
    version_codes+=("$(sed -n 's/^versionCode=//p' "$properties")")
    assets+=("$id-$version.zip")
done
tag="muyu-apps-${version_codes[0]}-${version_codes[1]}"

release_ready() {
    gh release view "$tag" --repo "$repo" --json isDraft,assets |
        jq -e --arg canvas "${assets[0]}" --arg wps "${assets[1]}" '
            (.isDraft | not) and
            ( [.assets[].name] | contains([$canvas, $wps, "SHA256SUMS.txt"]) )
        ' >/dev/null
}

case ${1:-} in
    check)
        if release_ready; then
            printf 'build=false\n' >> "$GITHUB_OUTPUT"
        else
            printf 'build=true\n' >> "$GITHUB_OUTPUT"
        fi
        ;;
    publish)
        if ! release_ready; then
            (
                cd dist
                sha256sum "${assets[@]}" > SHA256SUMS.txt
            )
            if ! gh release view "$tag" --repo "$repo" >/dev/null 2>&1; then
                gh release create "$tag" --repo "$repo" --target "$revision" --draft \
                    --title "Mi Canvas and WPS PC Level (${versions[0]}, ${versions[1]})" \
                    --notes "KernelSU modules for Xiaomi Pad 7 Pro (muyu) running PixelOS 17. Built from $revision. See the repository README for compatibility and installation details."
            fi
            gh release upload "$tag" --repo "$repo" --clobber \
                "dist/${assets[0]}" "dist/${assets[1]}" dist/SHA256SUMS.txt
            gh release edit "$tag" --repo "$repo" --draft=false
        fi
        release_ready

        # This branch contains only updater metadata. Publish it after the ZIPs
        # are downloadable, so KernelSU never advertises an incomplete release.
        metadata=$(mktemp -d)
        trap 'rm -rf "$metadata"' EXIT
        git -C "$metadata" init -q -b "$branch"
        remote=$(git remote get-url origin)
        git -C "$metadata" remote add origin "$remote"
        # Copy only the HTTP authentication configuration from actions/checkout.
        if auth=$(git config --local --get "http.https://github.com/.extraheader"); then
            git -C "$metadata" config "http.https://github.com/.extraheader" "$auth"
        fi
        if git -C "$metadata" ls-remote --exit-code --heads origin "$branch" >/dev/null; then
            git -C "$metadata" fetch --depth=1 origin "$branch"
            git -C "$metadata" reset --quiet --hard FETCH_HEAD
        fi
        for index in "${!modules[@]}"; do
            properties="modules/${modules[index]}/module.prop"
            id=$(sed -n 's/^id=//p' "$properties")
            version=$(sed -n 's/^version=//p' "$properties")
            code=${version_codes[index]}
            if [[ -f "$metadata/$id.json" ]] && ! jq -e --argjson code "$code" \
                '.versionCode <= $code' "$metadata/$id.json" >/dev/null; then
                echo "Keeping newer update metadata for $id" >&2
                continue
            fi
            jq -n --arg version "$version" --argjson code "$code" \
                --arg zip "https://github.com/$repo/releases/download/$tag/${assets[index]}" \
                '{version: $version, versionCode: $code, zipUrl: $zip}' > "$metadata/$id.json"
        done
        git -C "$metadata" add -- '*.json'
        if ! git -C "$metadata" diff --cached --quiet; then
            git -C "$metadata" -c user.name='github-actions[bot]' \
                -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
                commit -m "Publish KernelSU update manifests for $tag"
            git -C "$metadata" push origin "$branch"
        fi
        ;;
    *) echo "Usage: $0 check|publish" >&2; exit 2 ;;
esac
