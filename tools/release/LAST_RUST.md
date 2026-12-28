# The last release of the Rust app

A step for the owner of the repository. Nobody else and no script does it.

**Why.** Version 2 needs macOS 15 and comes as a folder on Windows. When `tools/release/channel` changes to `latest`, the
rolling release `latest` stops holding `opentalk.exe` and the disk image for macOS 13 and 14. Those users keep a download
only if the Rust app has an ordinary release of its own: `v1.1.0`. `publish.sh` therefore refuses to publish to `latest`,
or a tag `v2.*`, until a release `v1.1.0` holds `opentalk.exe` and `OpenTalk.dmg`.

**What it is built from.** The last commit of the Rust app, `9dedd6b6571c604001768a9ceba82ed401000085`. The tag points to
one commit on top of it. GitHub runs the release workflow of the commit a tag points to, so the old `release.yml` builds
it, signed with the certificates in the repository secrets, as every build until now.

**When.** Before the branch with version 2 is deleted. The commit is part of that branch; if the pull request is squashed,
`main` never contains it, and once the tag is pushed the tag keeps it.

## 1. Make the commit

In a clone of this repository with a clean working tree:

```sh
rust=9dedd6b6571c604001768a9ceba82ed401000085
notes=$(mktemp); cp tools/release/v1.1.0.md "$notes"   # read it, and change what you like
git fetch origin
git switch -c rust-1.1 "$rust"
sed -i.bak 's/^version = "1.0.0"$/version = "1.1.0"/' Cargo.toml && rm Cargo.toml.bak
cargo update --package opentalk --offline              # the same version in Cargo.lock
cp "$notes" docs/releases/v1.1.0.md
git add Cargo.toml Cargo.lock docs/releases/v1.1.0.md
git diff --cached --stat                               # exactly these three files, one line each in the first two
git commit -m "Release 1.1.0"
cargo metadata --locked --format-version 1 >/dev/null && echo "Cargo.lock fits"
```

If `cargo update --offline` complains about missing packages, run `cargo fetch` before the two version lines and repeat.

## 2. Publish it

```sh
git tag v1.1.0
git push origin v1.1.0
```

Only the tag is pushed; no branch is needed, and nothing goes to `main`. The workflow "release" takes about half an hour
and makes an ordinary release `v1.1.0`, marked as the latest one. It does not touch the rolling release `latest`.

## 3. Look at it

```sh
gh release view v1.1.0 --json isDraft,isPrerelease,assets --jq '.isDraft, .isPrerelease, (.assets[] | "\(.name) \(.size)")'
```

prints `false`, `false` and four files: `opentalk.exe`, `OpenTalk.dmg` and a `.sha256` for each. Install both once. On a
Mac that has OpenTalk already, the permissions for the microphone and for control of the Mac must still be there: that
shows that the usual certificate was used.

If the workflow fails, nothing was published. Fix the cause in a new commit on `rust-1.1`, then move the tag:

```sh
git push origin --delete v1.1.0 && git tag --force v1.1.0 && git push origin v1.1.0
```

## Later: the change to version 2

Wait until the workflow "ci" is green, on Windows and the Macs too, and the preview (`next`: Actions, release, "Run
workflow") works on real computers. Then write `latest` into `tools/release/channel` in a pull request of its own. From
its merge on, every push to `main` replaces the rolling release `latest`; `OpenTalk.apk` and other files added by hand
are never touched. The tag `v2.0.0` makes the ordinary release of version 2.
