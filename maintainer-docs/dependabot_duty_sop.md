# Dependabot Duty Standard Operating Procedure

## Background

Loculus uses Dependabot to keep dependencies up to date, configured per service in [`.github/dependabot.yml`](https://github.com/loculus-project/loculus/blob/main/.github/dependabot.yml). 

Most ecosystems group minor and patch updates, so one PR often bumps several dependencies.

All version updates are scheduled for 01:00 Switzerland time on the first Monday of the month, so they should all arrive as one batch. Scheduled runs can drift, though, so the batch may trickle in over the course of the Monday (or even the week). [Security updates](#security-updates) don't follow this schedule at all: they are triggered by new GitHub advisories and can land on any day.

### Changing `dependabot.yml`

Every change to `dependabot.yml` on `main` makes Dependabot run all updates straight away, outside the monthly schedule. To keep updates in one batch, only merge changes to it in merge week, after triage (see [Merge week](#merge-week)). Outside of merge week, any proposed changes to `dependabot.yml` should be added to a PR with the `dependabot-config` label and left to be merged in merge week.

Some dependencies are pinned via `ignore:` entries. Check the issue linked in the comment before changing one of these. Ignores should be rare: post in #team-dev before adding one and add a comment linking the issue that tracks the block. For example, `org.springdoc:springdoc-openapi-starter-webmvc-ui` is ignored from `3.2.1` onwards because it needs Jackson 3 ([#5753](https://github.com/loculus-project/loculus/issues/5753)).

## Rota

Dependabot duty rotates weekly between devs. Each month is split into:

- **[Merge week](#merge-week)**: the rota week starting on the first Monday of the month, when the monthly batch arrives. The dev on duty works through the batch of dependabot PRs.
- **[Upgrade weeks](#upgrade-weeks)**: all other rota weeks. The dev on duty works on the backlog of blocked or larger version upgrades.

In every week, the dev on duty also handles [security updates](#security-updates) as they come in. If you're unsure about anything when on duty, just ask in #team-dev on Slack.

## Merge week

The goal of merge week is that by the end of the week, every [open Dependabot PR](https://github.com/loculus-project/loculus/pulls/app%2Fdependabot) is either merged or turned into an issue. Merge week is for merging updates, not for doing complex upgrades: if a PR needs more than a small fix, hand it over to the upgrade backlog (see [Can't be merged](#cant-be-merged)) and move on.

Work through the week in this order:

1. **Triage.** Before merging dependabot PRs, go through all open ones and identify those that [can't be merged](#cant-be-merged).
2. **Merge the config PR.** Add the week's new `ignore:` entries to the open `dependabot-config` PR (or open one with that label if there isn't one), then merge it. This merges any pending config changes and the new ignores in one go, so Dependabot reruns all updates only once and regenerates grouped PRs without the ignored versions. Close any dependabot PRs for ignored versions that Dependabot doesn't close itself.
3. **Merge the rest.** Only then start merging the remaining PRs, following the protocol below. This includes any new PRs created by the config changes.

### CI is green

Green CI is a good sign that nothing major broke, but still:

- Check if any of the updated dependencies are marked with comments in the PR's 'Files changed' tab, there may be instructions to ignore certain versions or to also update another dependency if a version is bumped.
- For anything that can affect front-end styling (website, docs, keycloak/keycloakify), add the `preview` label and visually compare the preview against [main's preview](https://main.loculus.org/). This is good practice as the integration tests may not catch visual regressions.
- For (larger) keycloak changes, it is a good idea to login to the keycloak admin console and confirm this still works. You can find the URL for the keycloak server under the 'Keycloak server' section of the preview's API docs. The URL for the admin console will look like `https://authentication-<your preview prefix>.loculus.org/admin/master/console/`. For previews, the keycloak admin username/password are admin/admin.
- Potentially skim the `Release notes`/`Changelog` in the PR description for breaking changes or changes to behaviour Loculus relies on.

If everything looks in order you can approve the PR and merge it yourself. If you performed any manual tests or checked something on a preview, add a brief description of this to the approval message.

### CI is red

Read the failing workflow's logs. If the failure looks transient (ghcr timeout, github issue, test flake, ...), rerun the failed jobs and then review as above if everything is green afterwards.

If the update itself causes tests to fail and the fix is small, add it to the PR branch. If it isn't, treat the PR as [can't be merged](#cant-be-merged). Some tips:

- Check the release notes for a migration guide.
- For failing integration tests, grab the Playwright report: failed check → *View details* → *Summary* → *Artifacts* → `playwright-report-<browser>` (kept 30 days), then `npx playwright show-report ./playwright-report-firefox.zip` (works best in Chrome).
- LLMs are quite helpful for this class of problem.

### Can't be merged

Sometimes updates are actually blocked: mutually incompatible versions, or major bumps of core dependencies (Spring Boot, Tailwind) that need a larger migration. For these:

1. **Open an issue** saying what broke, what you tried and why it's blocked, and link the dependabot PR.
2. **Add the issue to the appropriate column in [Dependency backlog project board](https://github.com/orgs/loculus-project/projects/18)**, so it becomes part of the upgrade backlog.
3. **Add an `ignore:` entry** for the blocked versions to the `dependabot-config` PR, following the [rules for ignores](#changing-dependabotyml).

## Upgrade weeks

Outside merge week, the dev on duty works on the [Dependency backlog project board](https://github.com/orgs/loculus-project/projects/18). Try to pick the highest-impact item, for example an update that unblocks others, fixes a vulnerability or removes a long-standing pin.

If you started on an upgrade and don't finish by the end of the week, write down the current state and next steps in the issue so the next dev on duty can pick it up. When an upgrade lands, close the issue and open a (or update an existing) `dependabot-config` PR removing the corresponding `ignore:` entry (see [Changing `dependabot.yml`](#changing-dependabotyml)).

## Security updates

Whoever is on duty, in merge and upgrade weeks alike, should check the [security tab](https://github.com/loculus-project/loculus/security/dependabot) at least once a week and look at new alerts as they come in. For each alert, decide whether the vulnerability is reachable in practice:

- **Not reachable in practice** (which is often the case): dismiss the alert, giving the reason.
- **Trivial to fix**: fix it.
- **Needs more work**: open an issue in the private [security-issues](https://github.com/loculus-project/security-issues) repo.
