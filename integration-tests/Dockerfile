# Runs the integration tests against a deployed instance; used to seed previews (kubernetes/loculus/templates/preview-seed-job.yaml)
ARG PLAYWRIGHT_VERSION
FROM mcr.microsoft.com/playwright:v${PLAYWRIGHT_VERSION}-noble
WORKDIR /app
COPY package.json package-lock.json ./
RUN npm ci --no-audit --no-fund
COPY . .
ENV CI=true
CMD ["npx", "playwright", "test", "--reporter=list"]
