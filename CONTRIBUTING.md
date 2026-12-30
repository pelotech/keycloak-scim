# Contributing

Thank you for your interest in this project. This page tells you what a pull
request needs before we can merge it.

## Sign your commits

The `main` branch accepts only signed commits. GitHub blocks the merge of a
pull request that has an unsigned commit.

You can sign with an SSH key or a GPG key. See GitHub's guide:
[Signing commits](https://docs.github.com/en/authentication/managing-commit-signature-verification/signing-commits).

To sign all commits in this repository:

```sh
git config commit.gpgsign true
```

If you already pushed unsigned commits, sign them again and force-push:

```sh
git rebase --exec 'git commit --amend --no-edit -S' origin/main
git push --force-with-lease
```

Make sure that GitHub shows each commit as "Verified".

## Use Conventional Commits titles

[release-please](https://github.com/googleapis/release-please) writes the
changelog and sets the version from the commit titles. Use the
[Conventional Commits](https://www.conventionalcommits.org/) format for the
pull request title and for each commit title, for example:

- `feat: add a group filter` makes a minor release.
- `fix: keep the admin's edit when the SCIM server fails` makes a patch release.
- `docs:`, `test:`, `ci:`, and `chore:` make no release.

If your branch has commits such as "fix typo" or "address review", squash
them into one commit before the review ends. Do not edit `CHANGELOG.md`.
release-please updates it.

## Build and test

You need Java 21. The integration tests also need Docker.

```sh
./gradlew test                                  # unit tests only, no Docker
./gradlew integrationTest                       # integration tests, needs Docker
./gradlew integrationTest --tests '*GroupPropagationIT'   # one test class
./gradlew build                                 # everything, and the plugin JAR
```

The integration tests start real Keycloak and directory containers. Most
tests use a WireMock SCIM stub. `ScimConformanceIT` uses a real SCIM
server container (scim2-server), which checks each request against the
RFCs. First they build one Keycloak test image, with the plugin JAR
in it, from `src/integrationTest/docker/Dockerfile`. They run several test forks at the same time. If Docker has
little CPU or memory, for example Docker Desktop on a laptop or on Windows,
run one fork:

```sh
./gradlew build -PitForks=1
```

[docs/configuration.md](docs/configuration.md) lists the other test flags.

Please add tests for your change. A unit test is enough for most changes.
Add an integration test when the change depends on real Keycloak behavior.

## CI on pull requests from forks

For a pull request from a fork, GitHub holds the CI run until a maintainer
approves it. This is normal. You do not need to do anything.

## Code from other projects

This project is licensed under Apache-2.0. It is a fork of
[mitodl/keycloak-scim](https://github.com/mitodl/keycloak-scim), which came
from the libre.sh Keycloak SCIM plugin. Do not copy code from the libre.sh
project, or from any project with a license that does not agree with
Apache-2.0, such as the AGPL. You can use ideas from other projects, but
write the code yourself.
