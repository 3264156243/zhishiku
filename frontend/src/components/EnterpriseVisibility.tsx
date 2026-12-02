import { useRef, useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import { Alert, App, Modal, Radio, Space } from "antd";
import { api, ApiError, json } from "../api";
import type { Library } from "../api";

type Scope = "EXPLICIT_MEMBERS" | "ENTERPRISE_MEMBERS";

export default function EnterpriseVisibility({ library, onClose }: {
  library: Library;
  onClose: () => void;
}) {
  const cache = useQueryClient();
  const { message } = App.useApp();
  const [original] = useState({
    version: library.version,
    scope: library.visibility as Scope,
  });
  const [scope, setScope] = useState(original.scope);
  const [busy, setBusy] = useState(false);
  const saving = useRef(false);
  const [notice, setNotice] = useState<{ text: string; blocked: boolean }>();
  const stale = library.state !== "ACTIVE" || library.version !== original.version;
  const widened = scope === "ENTERPRISE_MEMBERS";
  const blocked = stale || notice?.blocked;

  async function save() {
    if (saving.current || blocked || scope === original.scope) return;
    saving.current = true;
    setBusy(true);
    setNotice(undefined);
    try {
      await api(
        `/libraries/${library.id}/enterprise-visibility`,
        json("PUT", { visibility: scope, version: original.version }),
      );
      await cache.invalidateQueries();
      message.success("可见范围已更新");
      onClose();
    } catch (failure) {
      const status = failure instanceof ApiError ? failure.status : undefined;
      const blocked = status === 409 || status === 403 || status === 404;
      setNotice({
        blocked,
        text: status === 409
          ? "知识库设置已变更，请关闭后重新打开并核对当前范围。"
          : failure instanceof Error ? failure.message : "保存失败，请稍后重试。",
      });
      if (blocked) void cache.invalidateQueries();
    } finally {
      saving.current = false;
      setBusy(false);
    }
  }

  return <Modal
    title={`可见范围 · ${library.name}`}
    open
    okText="确认变更"
    confirmLoading={busy}
    okButtonProps={{ disabled: blocked || scope === original.scope }}
    cancelButtonProps={{ disabled: busy }}
    keyboard={!busy}
    onCancel={() => { if (!saving.current) onClose(); }}
    onOk={() => void save()}
  >
    <Space direction="vertical" size="middle">
      <Radio.Group aria-label="企业共享库可见范围" value={scope} disabled={busy || blocked}
        onChange={event => setScope(event.target.value)}>
        <Space direction="vertical">
          <Radio value="EXPLICIT_MEMBERS">仅授权成员</Radio>
          <Radio value="ENTERPRISE_MEMBERS">全企业员工</Radio>
        </Space>
      </Radio.Group>
      <Alert type={widened ? "warning" : "info"} showIcon
        message={widened
          ? "企业有效账号将获得符合访问条件的已发布资料的阅读权限。"
          : "仅依靠全企业范围获得访问的员工将失去阅读权限。"}
        description="现有独立授权、资料白名单和来源权限继续生效。" />
      {(notice || stale) && <Alert type="error" showIcon
        message={notice?.text ?? "知识库设置已变更，请关闭后重新打开并核对当前范围。"} />}
    </Space>
  </Modal>;
}
