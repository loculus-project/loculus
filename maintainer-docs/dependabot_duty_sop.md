# Dependabot Duty Standard Operating Procedure

## Background

Loculus uses Dependabot to keep dependencies up to date, configured per service in [`.github/dependabot.yml`](https://github.com/loculus-project/loculus/blob/main/.github/dependabot.yml). 

Most ecosystems group minor and patch updates, so one PR often bumps several dependencies. Some dependencies are pinned via `ignore:` blocks, check the referenced issue before changing one of these.

All version updates are scheduled for 08:00 Switzerland time on the first Monday of the month (`cronjob: "0 8 * * MON#1"`), so they arrive as one batch at the start of merge week. `MON#1` is not standard cron but [fugit](https://github.com/floraison/fugit) syntax: GitHub doesn't document it, but Dependabot parses `cronjob` with fugit, see [dependabot-core#14035](https://github.com/dependabot/dependabot-core/issues/14035) before changing the schedule. Two caveats:

- **Security updates** are triggered by new GitHub advisories, not by `dependabot.yml`. They land on any day and also cover manifests the config doesn't list.
- Scheduled runs can drift, so the batch may trickle in over the course of the Monday (or even week).

## Rota

Dependabot duty rotates weekly between devs. Each month is split into:

- **Merge week**: the rota week starting on the first Monday of the month, when the monthly batch arrives. The dev on duty works through the monthly batch of dependabot PRs (see [Merge week](#merge-week)).
- **Upgrade weeks**: all other rota weeks. The dev on duty works on the backlog of blocked or larger version upgrades (see [Upgrade weeks](#upgrade-weeks)).

In every week, the dev on duty also handles [security updates](#security-updates) as they come in.

## Merge week

The goal of merge week is that by the end of the week, every [open Dependabot PR](https://github.com/loculus-project/loculus/pulls/app%2Fdependabot) is either merged or turned into an issue. Merge week is for merging updates, not for doing complex upgrades: if a PR needs more than a small fix, hand it over to the upgrade backlog (see [Can't be merged](#cant-be-merged)) and move on. For each open dependabot PR, work through the following protocol:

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

Sometimes updates are actually blocked: mutually incompatible versions, or major bumps of core dependencies (Spring Boot, Tailwind) that need a larger migration. Don't spend merge week on these. Instead:

1. **Open an issue** saying what broke, what you tried and why it's blocked, and link the dependabot PR.
2. **Add the issue to the appropriate column in [Dependency backlog project board](https://github.com/orgs/loculus-project/projects/18)**, so it becomes part of the upgrade backlog.
3. **Add an `ignore:` entry** to [`.github/dependabot.yml`](https://github.com/loculus-project/loculus/blob/main/.github/dependabot.yml) covering the blocked versions, with a comment linking the issue, then close the PR.

## Upgrade weeks

Outside merge week, the dev on duty works on the [Dependency backlog project board](https://github.com/orgs/loculus-project/projects/18). Try to pick the highest-impact item, for example an update that unblocks others, fixes a vulnerability or removes a long-standing pin.

If you don't finish an upgrade by the end of the week, write down the current state and next steps in the issue so the next dev on duty can pick it up. When an upgrade lands, remove the corresponding `ignore:` entry and close the issue.

## Security updates

Security updates arrive whenever an advisory is published, independent of the monthly schedule. Whoever is on duty should check the [security tab](https://github.com/loculus-project/loculus/security/dependabot) at least once a week, and address advisories as they come in, irrespective of whether it's a merge or upgrade week.
