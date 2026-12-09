# Maintenance Scripts

Throwaway utility scripts for one-off maintenance tasks.

## check_conda_versions.py

A simple script to check for updates to conda packages in `environment.yml` files. Dependabot updates these environments on its schedule (see `.github/dependabot.yml`); use this script to check by hand in between.

**Usage:**
```bash
python3 maintenance-scripts/check_conda_versions.py
```

Queries conda-forge and bioconda for the latest versions and reports which packages can be updated.

**Update process:**

1. **Check for updates**: Run the script to see which packages have newer versions available
2. **Update the versions**: Edit the environment files with the new versions:
   - `preprocessing/nextclade/environment.yml`
   - `ingest/environment.yml`
   - `ena-submission/environment.yml`
   - `raw-reads-processing/environment.yml`
   - `taxonomy/taxonomy_service/environment.yaml`
   - `taxonomy/ncbi_tax_download/environment.yaml`
3. **Keep ruff in sync**: ruff in `ena-submission/environment.yml` and the ruff hook rev in `.pre-commit-config.yaml` should match. Dependabot bumps them in separate PRs, so when merging one, update the other
4. **Pin all dependencies**: All dependencies should use exact version pinning (e.g., `=1.2.3`) rather than minimum version constraints (e.g., `>=1.2.3`) to ensure reproducible builds
5. **Run pre-commit**: After updating ruff or other linting tools, run pre-commit on all files to catch any new linting issues:
   ```bash
   pre-commit run --all-files
   ```
