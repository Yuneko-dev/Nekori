import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync, statSync } from "node:fs";
import { join } from "node:path";

const variants = process.argv.slice(2);
assert(variants.length, "Usage: node scripts/check-apks.mjs release [nightly]");

for (const variant of variants) {
  assert(["release", "nightly"].includes(variant), `Unknown variant: ${variant}`);
  const dir = join("app/build/outputs/apk", variant);
  const metadata = JSON.parse(readFileSync(join(dir, "output-metadata.json"), "utf8"));
  const nightly = variant === "nightly";
  assert.equal(metadata.variantName, variant);
  assert.equal(metadata.applicationId, nightly ? "app.yuneko.nekori.nightly" : "app.yuneko.nekori");

  const abis = ["universal", "arm64-v8a", "armeabi-v7a", "x86_64"];
  assert.equal(metadata.elements.length, abis.length, `Expected four ${variant} outputs`);
  const { versionName, versionCode } = metadata.elements[0];
  if (nightly) {
    const count = execFileSync("git", ["rev-list", "--count", "HEAD"], { encoding: "utf8" }).trim();
    assert(versionName.endsWith(`-${count}`), `Nightly ${versionName} should end in -${count}`);
  } else if (process.env.GITHUB_REF_TYPE === "tag") {
    assert.equal(process.env.GITHUB_REF_NAME, `v${versionName}`, "Tag must match the Stable version");
  }

  for (const abi of abis) {
    const name = `app-${abi}-${variant}.apk`;
    const output = metadata.elements.find((item) => item.outputFile === name);
    assert(output, `Missing ${name} in Gradle metadata`);
    assert.deepEqual(output.filters, abi === "universal" ? [] : [{ filterType: "ABI", value: abi }]);
    assert.equal(output.versionName, versionName);
    assert.equal(output.versionCode, versionCode);
    const file = statSync(join(dir, name));
    assert(file.isFile() && file.size > 0, `Empty or invalid ${name}`);
  }
  console.log(`Verified ${metadata.applicationId} ${versionName}: ${abis.join(", ")}`);
}
