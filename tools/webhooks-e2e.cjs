const https = require("node:https");
const { createHmac, timingSafeEqual } = require("node:crypto");
const { fs, path, root, assert, setup, upload, openUi, get, until, passed, report, run } =
  require("./governance-e2e-support.cjs");

async function main() {
  const key = Buffer.from(process.env.KNOWLEDGE_WEBHOOK_SECRET, "base64url");
  assert.equal(key.length, 32);
  const received = [];
  let response = 500;
  let redirects = 0;

  function valid(body, timestamp, signature) {
    if (!/^\d+$/.test(timestamp ?? "") || !/^v1=[0-9a-f]{64}$/.test(signature ?? "")) return false;
    if (Math.abs(Date.now() / 1000 - Number(timestamp)) > 300) return false;
    const expected = createHmac("sha256", key).update(timestamp + ".").update(body).digest();
    return timingSafeEqual(expected, Buffer.from(signature.substring(3), "hex"));
  }

  const server = https.createServer({
    cert: fs.readFileSync(process.env.WEBHOOK_TEST_CERT),
    key: fs.readFileSync(process.env.WEBHOOK_TEST_KEY),
  }, (req, res) => {
    if (req.url === "/unexpected") ++redirects;
    if (req.url !== "/events" || req.method !== "POST") {
      res.writeHead(404).end();
      return;
    }
    const chunks = [];
    req.on("data", chunk => chunks.push(chunk));
    req.on("end", () => {
      const body = Buffer.concat(chunks);
      const timestamp = req.headers["x-knowledge-timestamp"];
      const signature = req.headers["x-knowledge-signature"];
      const signed = valid(body, timestamp, signature);
      const status = signed ? response : 401;
      received.push({ body, signed, timestamp, signature, status });
      if (status === 500) response = 200;
      res.writeHead(status, status === 302 ? { Location: "/unexpected" } : {}).end();
    });
  });
  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(8097, "127.0.0.1", resolve);
  });
  try {
    const { owner, editor, library } = await setup("webhook");
    const page = await openUi();
    await page.getByText("管理与更多", { exact: true }).click();
    await page.getByRole("button", { name: "事件回调", exact: true }).click();
    await page.getByRole("combobox", { name: "选择有管理权限的知识库" }).click();
    await page.locator(".ant-select-dropdown").getByText("提醒策略验证库", { exact: true }).click();
    await page.getByRole("button", { name: "启用回调", exact: true }).click();
    await page.getByText("回调已启用", { exact: true }).waitFor();
    passed("管理员在自己负责的知识库启用回调");

    const deliveries = () => get(owner, "/api/admin/webhooks/" + library + "/deliveries");
    await upload(editor, owner, library, "独立回调验签");
    await until(async () => (await deliveries())[0]?.state === "SUCCEEDED", "automatic retry");
    assert.deepEqual(received.map(event => event.status), [500, 200]);
    assert.ok(received.every(event => event.signed));
    assert.deepEqual(received[0].body, received[1].body);
    const first = received[0];
    assert.equal(valid(Buffer.concat([first.body, Buffer.from(" ")]), first.timestamp, first.signature), false);
    const body = JSON.parse(first.body);
    assert.deepEqual(Object.keys(body).sort(), ["eventId", "libraryId", "occurredAt", "schemaVersion", "type"]);
    assert.equal(body.schemaVersion, 1);
    assert.equal(body.libraryId, library);
    assert.equal(body.eventId, (await deliveries())[0].eventId);
    assert.equal(body.type, "DOCUMENT_APPROVED");
    passed("真实 HTTPS 独立验签，拒绝篡改，500 后重试保持原事件编号和原始请求体");

    response = 302;
    await upload(editor, owner, library, "禁止回调重定向");
    await until(async () => (await deliveries())[0]?.state === "FAILED", "redirect fails");
    assert.equal(received.length, 3);
    assert.equal(received[2].status, 302);
    assert.equal(redirects, 0);
    passed("HTTP 302 记录为失败，接收器未收到重定向请求");

    response = 200;
    await page.getByRole("button", { name: "手动重投", exact: true }).click();
    await page.getByRole("button", { name: /^确\s*定$/ }).click();
    await until(async () => (await deliveries())[0]?.state === "SUCCEEDED", "manual retry");
    assert.deepEqual(received[2].body, received[3].body);
    assert.equal(received[3].status, 200);
    assert.equal((await deliveries())[0].manualRetries, 1);
    passed("网页手动重投可恢复失败事件，事件编号和请求体保持原值");

    await page.getByRole("button", { name: "停用回调", exact: true }).click();
    await page.getByRole("button", { name: /^确\s*定$/ }).click();
    await page.locator(".ant-tag").getByText("回调已停用", { exact: true }).waitFor();
    await upload(editor, owner, library, "退订后不入队");
    assert.equal((await deliveries()).length, 2);
    assert.equal(received.length, 4);
    passed("网页停用后新审核事件不入队");

    await page.screenshot({ path: path.join(root, "docs/evidence/webhooks-desktop.png"), fullPage: true, animations: "disabled" });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await page.screenshot({ path: path.join(root, "docs/evidence/webhooks-mobile.png"), fullPage: true, animations: "disabled" });
    passed("桌面与 390px 视口可查看投递记录，页面无横向溢出");
    report("webhooks", { transport: "HTTPS loopback test receiver" });
  } finally {
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  }
}
run(main, "webhooks");
