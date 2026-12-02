import { ConsoleMessage, expect, type Response, type TestInfo } from '@playwright/test';
import { test as base } from './browser-crash.fixture';

/** Permits console errors containing `description` for the rest of the test. */
export const allowConsoleError = (test: { info: () => TestInfo }, description: string) =>
    test.info().annotations.push({ type: 'allow-console-error', description });

export const test = base.extend({
    page: async ({ page, browserName }, use, testInfo) => {
        // The `server` and `content-type` headers tell whether the ingress or the service itself answered
        const failedResponses: string[] = [];
        const handleResponse = (response: Response) => {
            if (response.status() >= 400) {
                const { server, 'content-type': contentType } = response.headers();
                failedResponses.push(
                    `${response.request().method()} ${response.url()} -> ${response.status()} (server: ${server ?? '-'}, content-type: ${contentType ?? '-'})`,
                );
            }
        };

        const handleConsole = (msg: ConsoleMessage) => {
            if (msg.type() === 'warning' || msg.type() === 'error') {
                const messageText = msg.text();

                // Filter out known harmless warnings/errors
                const harmlessMessages = [
                    'Form submission canceled because the form is not connected',
                    'ERR_INCOMPLETE_CHUNKED_ENCODING',
                    "Response to preflight request doesn't pass access control check", // LAPIS sometimes hangs up preflight requests for unknown reasons
                    'has been externalized for browser compatibility.',
                ];

                // A test that must provoke a failed request annotates itself: the browser logs
                // "Failed to load resource" for any non-2xx response, which no code here emits.
                const isHarmless =
                    harmlessMessages.some((harmless) => messageText.includes(harmless)) ||
                    testInfo.annotations.some(
                        (annotation) =>
                            annotation.type === 'allow-console-error' &&
                            messageText.includes(annotation.description ?? ''),
                    );

                if (!isHarmless && browserName === 'chromium') {
                    // For "Failed to load resource", the location is the URL of the failed request
                    const source = msg.location().url;
                    const details = [
                        `Unexpected console ${msg.type()}: ${messageText}`,
                        `  source: ${source || '(none)'}`,
                        `  page: ${page.url()}`,
                        ...failedResponses.map(
                            (failedResponse) => `  failed response: ${failedResponse}`,
                        ),
                    ];
                    expect(false, details.join('\n')).toBe(true);
                }
            }
        };
        page.on('response', handleResponse);
        page.on('console', handleConsole);
        await use(page);
        page.off('console', handleConsole);
        page.off('response', handleResponse);
    },
});
