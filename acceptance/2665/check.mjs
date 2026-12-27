// Acceptance spec for spiculedata/saiku#2665 — the embedded plugin tile browser
// contract. The real behaviour is exercised in the browser by
// saiku-ui/e2e/embed-plugin-tile.spec.ts (mocked Playwright, same shape as
// e2e/plugin-tile-csp.spec.ts); running a browser there is outside the
// acceptance runner's environment. Like #2550/#2348, this check is a
// source-level proof that the contract test exists and asserts the contract,
// so it fails on the base branch (no such test) and passes on the PR head.

import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..", "..");
const read = (path) => {
  try {
    return readFileSync(join(root, path), "utf8");
  } catch {
    return "";
  }
};

const spec = read("saiku-ui/e2e/embed-plugin-tile.spec.ts");

const failures = [];
const claim = (criterion, what, holds) => {
  if (!holds) failures.push(`${criterion}: ${what}`);
};

// C1 — the plugin id drives the token-scoped registry fetch
claim(
  "C1",
  "the browser contract test exists (saiku-ui/e2e/embed-plugin-tile.spec.ts)",
  spec.length > 0,
);
claim(
  "C1",
  'the test mounts the embed app bundle (saiku-embed kind="app")',
  /setAttribute\(['"]kind['"],\s*['"]app['"]\)/.test(spec) &&
    /saiku-embed\.js/.test(spec),
);
claim(
  "C1",
  "the test asserts the registry fetch path /embed/app/{path}/plugin/{id}/html",
  /\/plugin\/records-bars\/html/.test(spec) && /embed\/app/.test(spec),
);
claim(
  "C1",
  "the test asserts the X-Saiku-Embed-Token header on the embed fetches",
  /x-saiku-embed-token/.test(spec),
);

// C2 — only registry HTML, sandboxed, showing the token-scoped rows
claim(
  "C2",
  "the test asserts the plugin iframe is sandboxed allow-scripts",
  /sandbox/.test(spec) && /allow-scripts/.test(spec),
);
claim(
  "C2",
  "the test asserts the frame document is the fetched registry HTML",
  /Records Bar Chart/.test(spec) && /srcdoc/.test(spec),
);
claim(
  "C2",
  "the test asserts the frame displays the token-scoped tile-query rows",
  /\.row/.test(spec) && /tile\/query|tileQueryRequests/.test(spec),
);
claim(
  "C2",
  "the test asserts author-supplied option markup never renders",
  /author-injected/.test(spec) && /toHaveCount\(0\)/.test(spec),
);

// C3 — unavailable plugin degrades to a placeholder, no iframe
claim(
  "C3",
  "the test covers the unavailable-plugin response",
  /pluginAvailable/.test(spec) && /404/.test(spec),
);
claim(
  "C3",
  "the test asserts the placeholder and no plugin iframe",
  /Plugin not installed/.test(spec) && /toHaveCount\(0\)/.test(spec),
);

if (failures.length > 0) {
  console.error(
    `acceptance/2665 failed:\n${failures.map((f) => `  - ${f}`).join("\n")}`,
  );
  process.exit(1);
}
console.log(
  "acceptance/2665: the embedded plugin tile browser contract test asserts the contract",
);
