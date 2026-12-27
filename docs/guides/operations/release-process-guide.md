---
title: "Release guide"
type: guide
domain: [cicd, operations, release]
description: "How to publish a CycleTime release: test the native builds, start the release workflow, approve it, move the plugin to it, and optionally handle container tags"
dependencies: [../../concepts/cicd/cicd-pipeline-concept.md]
related: [../../examples/cicd/git-cliff-configuration-example.md, ../../operations/deployment-guide.md, ../../../plugin/README.md]
keywords: [release, publish, approval, checksums, plugin, container, promotion, rollback]
estimated_time: 1 hour, mostly waiting
difficulty: intermediate
last_updated: 2026-12-27
---

# Release guide

A release has two steps, and each needs a person:

1. `release.yml` publishes the programs as a GitHub release, after approval.
2. Merging the branch it creates into `main` moves the plugin to that release. Only then do people who install or update the plugin get it.

```mermaid
sequenceDiagram
    actor M as Maintainer
    participant W as release.yml
    actor R as Reviewer
    participant G as GitHub release
    M->>W: Run with a version, from main
    W->>W: Check request, write notes
    W->>W: Build for every platform, install on clean machines
    W->>R: Ask for approval
    R->>W: Approve
    W->>G: Programs and checksums
    W->>M: Branch release/vX.Y.Z
    M->>M: Merge the branch into main
```

## Once, before the first release

In the repository settings under Environments, create `release` and add a required reviewer. The workflow refuses to run without one.

## Release

1. **Check `main`.** The last `cicd.yml` run on it is green.
2. **Try the native builds** if they changed: run `native-test.yml` by hand. It publishes nothing.
3. **Start.** Actions, Release, Run workflow, on branch `main`. Enter the version as `X.Y.Z`, without a `v`. Tick the container box only if you want the image as well. The run stops early if the version is not in this form or exists already.
4. **Read the notes.** The summary of the run shows the release notes that [git-cliff](../../examples/cicd/git-cliff-configuration-example.md) wrote from the commit messages.
5. **Approve.** After the builds and the installs on clean machines have passed, the job "Publish" waits. Approve or reject it there. Nothing is public before that.
6. **Merge the plugin branch.** The run pushes `release/vX.Y.Z` with the new version and checksums. Open a pull request from the link in the summary and merge it.
7. **Check as a user.** On a machine without CycleTime: `claude plugin install cycletime --marketplace spiralhouse/cycletime`, start a session, then `~/.cycletime/bin/cycletime status`.

A release holds one program each for macOS arm64 and x64 and for Linux x64 and arm64, a jar for everything else, and `checksums.txt`.

## Choose a version

| Change | Version |
|---|---|
| Fixes only | `0.8.0` to `0.8.1` |
| New features | `0.8.1` to `0.9.0` |
| People have to change something themselves | say so in the notes; from 1.0 on, raise the first number |

## Take a release back

- **Not merged yet:** delete the branch `release/vX.Y.Z`. Plugin users never see the release. You can then delete the GitHub release too.
- **Already merged:** revert the merge. New installs get the older version again. People who have already updated may keep the new one.
- **After a database change:** an older program may not read the newer database. Users can restore the backup that CycleTime made before the change, from `~/.cycletime/backups`. In most cases a new fixed release is better than going back.

Do not replace the files of a published release. The checksums in the plugin would no longer match and every download would be refused.

## Container image

With the box ticked, the release also pushes `ghcr.io/spiralhouse/cycletime` with the tags `X.Y.Z` and `dev`. `X.Y.Z` stays on that image; the others move.

`promote.yml` moves tags to an image that exists. It builds nothing, and it does not start or test the image.

| From, to | Tags it sets | Conditions |
|---|---|---|
| `dev`, `staging` | `staging`, `pre-release`, `X.Y.Z-staging-<time>` | 2 hours in `dev` |
| `staging`, `production` | `production`, `latest`, `X.Y.Z-production-<time>` | 24 hours in `staging`, and a reason |

The waiting times can be changed when you start it. To go back, run it again with the older version. This repository contains no server deployment: whoever runs an image decides when to pull it. See [Run in Docker](../../operations/deployment-guide.md).
