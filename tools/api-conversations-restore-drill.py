"""Restore open conversation bindings, turns, and deletion markers on the isolated test schema."""
import datetime
import json
import runpy
import socket
import urllib.error
import urllib.request
import uuid

from project_data import ROOT, audit, backup, load_config, sql
application = runpy.run_path(str(ROOT / "tools/test-api-writes-recovery.py"))["application"]
restore = runpy.run_path(str(ROOT / "tools/restore-test.py"))["restore"]


def invoke(fixture, suffix="", key=None, payload=None):
    headers = {"Authorization": "Bearer " + fixture["token"]}
    if key is not None:
        headers.update({"Content-Type": "application/json", "Idempotency-Key": key})
    request = urllib.request.Request(
        f'http://127.0.0.1:8081/api/open/v1/libraries/{fixture["library"]}/conversations' + suffix,
        data=None if payload is None else json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers=headers,
    )
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return response.status, json.load(response)["data"]
    except urllib.error.HTTPError as e:
        return e.code, None


def main():
    config_path = ROOT / ".local/e2e.properties"
    config = load_config(config_path)
    if config["_schema"] != "zhixu_security_test":
        raise ValueError("Recovery is limited to the isolated test schema.")
    fixture = json.loads((ROOT / ".local/api-conversations-fixture.json").read_text(encoding="utf-8"))
    assert fixture["schema"] == config["_schema"]
    with socket.socket() as probe:
        assert probe.connect_ex(("127.0.0.1", 8081)) != 0, "Stop isolated services first."
    conversation_id = int(fixture["survivingId"])
    suffix = f"/{conversation_id}"
    queries = [
        "SELECT * FROM api_conversation ORDER BY credential_id,request_key;",
        f"SELECT * FROM conversation_turn WHERE conversation_id={conversation_id} ORDER BY id;",
        f"SELECT * FROM model_call WHERE conversation_id={conversation_id} ORDER BY id;",
        "SELECT * FROM audit_event ORDER BY id;",
    ]
    before = [sql(config, query) for query in queries]
    assert len(before[0]) == 2 and len(before[1]) == len(before[2]) == 1
    assert sql(config, "SELECT version FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 1;") == [["29"]]
    tag = "api_conversations_" + uuid.uuid4().hex
    snapshot = ROOT / ".local/backups" / tag
    manifest = backup(config, snapshot)
    sql(config, f"""START TRANSACTION;
        DELETE FROM api_conversation;
        UPDATE conversation_turn SET answer='restore drill' WHERE conversation_id={conversation_id};
        DELETE FROM audit_event WHERE action='API_V1_CONVERSATION_ASKED';
        COMMIT;""")
    assert not sql(config, queries[0])
    assert sql(config, f"SELECT answer FROM conversation_turn WHERE conversation_id={conversation_id};") == [["restore drill"]]
    result = restore(snapshot, config_path, ROOT / ".local/restore-drill" / tag)
    assert [sql(config, query) for query in queries] == before
    checked = audit(load_config(result["config"]))
    assert checked["valid"] and checked["verifiedObjects"] == len(manifest["objects"])
    with application(result["config"], ROOT / ".local/api-conversations-recovery.log"):
        status, data = invoke(fixture, suffix)
        assert status == 200 and data["conversation"]["apiManaged"] and len(data["turns"]) == 1
        assert data["turns"][0]["evidence"][0]["documentId"] == fixture["document"]
        assert invoke(fixture, suffix + "/turns", fixture["survivingTurn"], {"question": "差旅", "version": 0}) == (200, data)
        status, created = invoke(fixture, "", fixture["survivingKey"], {"title": "问答恢复演练"})
        assert status == 200 and created["id"] == conversation_id
        assert invoke(fixture, "", fixture["deletedKey"], {"title": "差旅集成会话"})[0] == 404
        assert [sql(config, query) for query in queries[:3]] == before[:3]
    checks = [
        "绑定、问答及审计发生实际修改后从备份恢复",
        "恢复后真实 Bearer 请求读取授权引用",
        "重放创建及提问不产生新会话、轮次或台账",
        "已删除会话的原创建标识继续返回404",
    ]
    report = {"recordedAt": datetime.datetime.now().astimezone().isoformat(), "schema": config["_schema"],
              "passed": len(checks), "checks": checks, "verifiedObjects": checked["verifiedObjects"]}
    (ROOT / "docs/evidence/api-conversations-restore-summary.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"API conversations: {len(checks)} restore checks passed.")


if __name__ == "__main__":
    main()
