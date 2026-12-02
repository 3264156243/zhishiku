const { request } = require(process.env.PLAYWRIGHT_MODULE || "playwright");
const fs = require("fs"),
  path = require("path"),
  assert = require("assert/strict");
const root = path.resolve(__dirname, "..");
const config = Object.fromEntries(
  fs
    .readFileSync(path.join(root, ".local/e2e.properties"), "utf8")
    .split(/\r?\n/)
    .filter((l) => l.includes("="))
    .map((l) => {
      const i = l.indexOf("=");
      return [l.slice(0, i), l.slice(i + 1)];
    }),
);
const fixture = JSON.parse(
  fs.readFileSync(
    path.join(root, ".local/knowledge-statistics-fixture.json"),
    "utf8",
  ),
);
async function main() {
  const client = await request.newContext({ baseURL: "http://127.0.0.1:8081" });
  try {
    let csrf = await (await client.get("/api/auth/csrf")).json();
    assert.equal(
      (
        await client.post("/api/auth/login", {
          headers: { [csrf.headerName]: csrf.token },
          form: {
            username: "admin",
            password: config["knowledge.bootstrap.password"],
          },
        })
      ).status(),
      200,
    );
    async function get(route) {
      const r = await client.get(route);
      assert.equal(r.status(), 200);
      return r.json();
    }
    const assets = await get(
      `/api/statistics/assets?libraryId=${fixture.library}`,
    );
    assert.equal(assets.documents, 2);
    assert.equal(assets.bytes, 12);
    assert.equal(assets.effective, 0);
    const usage = await get(
      `/api/statistics/usage?libraryId=${fixture.library}`,
    );
    assert.equal(usage.searches, fixture.searches);
    assert.equal(usage.questions, fixture.questions);
    assert.equal(usage.zeroResults, fixture.zeroResults);
    assert.equal(usage.dailyActive, 2);
    assert.ok(!JSON.stringify(usage).includes("privatesearchshouldnotappear"));
    assert.equal(
      (await client.get(`/api/documents/${fixture.document}`)).status(),
      404,
    );
    console.log(
      "Restored asset, numeric usage, active-account aggregation and document ACL verified by actual login.",
    );
  } finally {
    await client.dispose();
  }
}
main().catch((error) => {
  console.error(
    String(error.stack || error).replaceAll(
      config["knowledge.bootstrap.password"],
      "[redacted]",
    ),
  );
  process.exitCode = 1;
});
