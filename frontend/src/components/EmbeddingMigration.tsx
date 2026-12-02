import { useEffect, useState } from "react";
import { Alert, App, Button, Empty, Form, Input, InputNumber, List, Space, Tag, Typography } from "antd";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { api, json } from "../api";

type Target = { version: number; model: string; dimensions: number; createdBy: string | null; createdAt: string | null; provider?: string };
type Configuration = { target: Target; currentModel: string; currentDimensions: number; writable: boolean;
  currentProvider?: string; targetProbeAvailable?: boolean };
type Probe = { targetVersion: number; provider: string; model: string; dimensions: number; passed: boolean; code: string; checkedAt: string };
type Item = { documentId: number; title: string; action: string; reason: string; currentChunks: number; targetChunks: number };
type Preview = { target: Target; checkedAt: string; checksPassed: boolean; blockers: { code: string; message: string }[];
  currentChunks: number; targetChunks: number; estimateComplete: boolean; estimatedVectorBytes: number | null;
  keep: number; rebuild: number; build: number; excluded: number; blocked: number; items: Item[] };
const labels: Record<string, string> = { KEEP: "可保留", REBUILD: "需重建", BUILD: "待建立", EXCLUDED: "不参与", BLOCKED: "需处理" };

export default function EmbeddingMigration({ library, active }: { library: number; active: boolean }) {
  const { message } = App.useApp();
  const queries = useQueryClient();
  const [form] = Form.useForm<{ model: string; dimensions: number; provider?: string }>();
  const [dirty, setDirty] = useState(false);
  const [baseVersion, setBaseVersion] = useState(0);
  const [busy, setBusy] = useState(false);
  const [requested, setRequested] = useState(false);
  const [historyOpen, setHistoryOpen] = useState(false);
  const [before, setBefore] = useState<number>();
  const [error, setError] = useState<string>();
  const [probe, setProbe] = useState<Probe>();
  const path = `/admin/embedding-index/libraries/${library}/migration-target`;
  const configuration = useQuery({ queryKey: ["embedding-migration-target", library], queryFn: ({ signal }) => api<Configuration>(path, { signal }),
    enabled: active, retry: false, refetchInterval: active ? 5000 : false, refetchOnWindowFocus: false });
  const current = configuration.isError ? undefined : configuration.data;
  const outdated = current != null && current.target.version !== baseVersion;
  useEffect(() => {
    if (active && current && !dirty) {
      form.setFieldsValue({ model: current.target.model, dimensions: current.target.dimensions, provider: current.target.provider });
      setBaseVersion(current.target.version);
    }
  }, [active, configuration.dataUpdatedAt, dirty, form]);
  useEffect(() => { if (!active) { setRequested(false); setHistoryOpen(false); setError(undefined); setProbe(undefined); } }, [active]);
  useEffect(() => { setBefore(undefined); setProbe(undefined); }, [current?.target.version, current?.targetProbeAvailable]);
  const preview = useQuery({ queryKey: ["embedding-migration-preview", library, baseVersion],
    queryFn: ({ signal }) => api<Preview>(`${path}/preview`, { ...json("POST", { version: baseVersion }), signal }),
    enabled: active && requested && !dirty && !outdated && !configuration.isError && baseVersion > 0,
    retry: false, refetchInterval: active && requested && !dirty && !outdated ? 5000 : false, refetchOnWindowFocus: false });
  const history = useQuery({ queryKey: ["embedding-migration-history", library, current?.target.version, before],
    queryFn: ({ signal }) => api<{ items: Target[]; nextBefore: number | null }>(`${path}/revisions${before == null ? "" : `?before=${before}`}`, { signal }),
    enabled: active && historyOpen && current != null, retry: false, refetchInterval: active && historyOpen ? 5000 : false });
  const report = !preview.isError && requested && !dirty && !outdated && active ? preview.data : undefined;
  async function reload() {
    setRequested(false); setDirty(false); setError(undefined); setProbe(undefined);
    await queries.cancelQueries({ queryKey: ["embedding-migration-preview", library] });
    await configuration.refetch();
  }
  async function save(values: { model: string; dimensions: number; provider?: string }) {
    if (!current || outdated || busy) return;
    setBusy(true); setError(undefined); setRequested(false); setProbe(undefined);
    try {
      await api(path, json("PUT", { ...values, version: baseVersion }));
      setDirty(false); await configuration.refetch(); message.success("迁移目标已保存，当前模型与索引保持不变");
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "保存失败，请重试");
      await configuration.refetch();
    } finally { setBusy(false); }
  }
  async function probeTarget() {
    if (!active || !current?.targetProbeAvailable || !current.writable || outdated || dirty || busy) return;
    setBusy(true); setProbe(undefined); setError(undefined);
    try {
      setProbe(await api<Probe>(`${path}/probe`, json("POST", { version: baseVersion })));
      await configuration.refetch();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : "核验失败，请重新载入目标");
      await configuration.refetch();
    } finally { setBusy(false); }
  }
  if (configuration.isError) return <Alert type="error" showIcon message="无法读取迁移配置，已隐藏旧配置和影响清单"
    action={<Button onClick={() => void reload()}>重试</Button>} />;
  if (!current) return <span role="status">正在读取迁移配置</span>;
  return <Space direction="vertical" size="middle" style={{ width: "100%" }}>
    <Typography.Text>当前运行 {current.currentProvider ? current.currentProvider + " · " : ""}{current.currentModel} · {current.currentDimensions} 维</Typography.Text>
    <Typography.Text type="secondary">保存目标后可核对涉及的资料与索引容量。</Typography.Text>
    {!current.writable && <Alert type="info" message="知识库当前只读，可以核对影响，不能修改迁移目标" />}
    {outdated && dirty && <Alert type="warning" message="目标配置已被更新，请重新载入后编辑"
      action={<Button onClick={() => void reload()}>重新载入</Button>} />}
    {error && <Alert type="error" message={error} />}
    <Form name={`embedding-migration-${library}`} form={form} layout="vertical" onFinish={save} onValuesChange={() => { setDirty(true); setRequested(false); setError(undefined); setProbe(undefined); }}>
      {current.currentProvider && <Form.Item name="provider" label="目标提供方标识"
        rules={[{ required: true, pattern: /^[a-z][a-z0-9-]{0,63}$/, message: "请输入由小写字母、数字和短横线组成的提供方标识" }]}>
        <Input maxLength={64} disabled={busy || !current.writable || (outdated && dirty)} autoComplete="off" />
      </Form.Item>}
      <Form.Item name="model" label="目标模型标识" rules={[{ required: true, message: "请输入目标模型标识" }, { pattern: /^[A-Za-z0-9][A-Za-z0-9._:/@+\-]{0,119}$/, message: "请输入120字符以内的有效模型标识" }]}>
        <Input maxLength={120} disabled={busy || !current.writable || (outdated && dirty)} autoComplete="off" />
      </Form.Item>
      <Form.Item name="dimensions" label="目标向量维度" rules={[{ required: true, message: "请输入目标向量维度" }]}>
        <InputNumber min={128} max={4096} precision={0} style={{ width: "100%" }} disabled={busy || !current.writable || (outdated && dirty)} />
      </Form.Item>
      <Space wrap>
        <Button htmlType="submit" disabled={busy || !current.writable || (outdated && dirty)} loading={busy}>保存迁移目标</Button>
        <Button type="primary" aria-label="核对迁移影响" aria-busy={requested && preview.isFetching}
          disabled={busy || dirty || outdated || baseVersion === 0 || configuration.isFetching}
          loading={requested && preview.isFetching} onClick={() => { setRequested(true); if (requested) void preview.refetch(); }}>核对迁移影响</Button>
        <Button disabled={busy} onClick={() => void reload()}>重新载入</Button>
      </Space>
    </Form>
    <Typography.Text type="secondary">{baseVersion === 0 ? "尚未保存迁移目标。上方默认值来自当前运行配置。" : `已保存目标 V${baseVersion}。`}{dirty ? " 有未保存修改，保存后才能核对。" : ""}</Typography.Text>
    {current.targetProbeAvailable != null && baseVersion > 0 && <Space direction="vertical" size="small">
      <Typography.Text type="secondary">接口核验只向获批模型发送固定样例，用于检查模型标识和向量格式。</Typography.Text>
      <Button disabled={!current.targetProbeAvailable || !current.writable || dirty || outdated || busy}
        onClick={() => void probeTarget()}>核验模型接口</Button>
      {!current.targetProbeAvailable && <Typography.Text type="secondary">部署端暂未批准此目标的接口核验。</Typography.Text>}
      {probe && active && !dirty && !outdated && current.targetProbeAvailable && probe.targetVersion === current.target.version &&
        <Alert showIcon type={probe.passed ? "success" : "warning"}
          message={probe.passed ? "模型接口核验通过" : "模型接口核验未通过"}
          description={probe.passed ? `已确认目标 V${probe.targetVersion} 返回 ${probe.dimensions} 维向量。构建和切换需另行核对。`
            : "服务响应未通过模型标识、维度或数值校验，或模型暂不可用。请核对部署配置后重试。"} />}
    </Space>}
    {requested && preview.isError && <Alert type="error" showIcon message="无法核对迁移影响，已隐藏旧清单"
      description={preview.error instanceof Error ? preview.error.message : "请检查当前权限与目标配置。"}
      action={<Button onClick={() => void reload()}>重新载入</Button>} />}
    {report && <Space role="region" aria-label="迁移影响清单" direction="vertical" size="small" style={{ width: "100%" }}>
      <Alert type={report.checksPassed ? "info" : "warning"} showIcon
        message={report.checksPassed ? "兼容检查通过，尚未执行迁移" : "迁移前仍有事项需要处理"}
        description={report.blockers.length > 0 ? <ul style={{ paddingInlineStart: 20, marginBlock: 0 }}>{report.blockers.map(item => <li key={item.code}>{item.message}</li>)}</ul> : "此结果仅核对配置和资料元数据，不代表模型连通性、语义质量或生产容量已通过。"} />
      <Typography.Text type="secondary">核对时间：{new Date(report.checkedAt).toLocaleString()} · 目标 V{report.target.version}</Typography.Text>
      <Typography.Text>可保留 {report.keep} · 需重建 {report.rebuild} · 待建立 {report.build} · 不参与 {report.excluded} · 需处理 {report.blocked}</Typography.Text>
      <Typography.Text type="secondary">当前 {report.currentChunks} 段；目标{report.estimateComplete ? "预计" : "至少"} {report.targetChunks} 段。
        {report.estimatedVectorBytes != null ? `向量原始字节约 ${(report.estimatedVectorBytes / 1024 / 1024).toFixed(2)} MiB，不含数据库、快照和原件开销。` : "存在超限资料，未生成完整容量估算。"}</Typography.Text>
      <List dataSource={report.items} pagination={{ pageSize: 5, size: "small", hideOnSinglePage: true }}
        locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="此库暂无待核对资料" /> }}
        renderItem={item => <List.Item key={item.documentId}>
          <Space direction="vertical" size={2} style={{ width: "100%", overflowWrap: "anywhere" }}>
            <Space wrap><Tag color={item.action === "KEEP" ? "green" : ["REBUILD", "BLOCKED"].includes(item.action) ? "orange" : "default"}>{labels[item.action]}</Tag><span>{item.title}</span></Space>
            <Typography.Text type="secondary">{item.reason} · 当前 {item.currentChunks} 段／目标{item.action === "BLOCKED" ? "至少" : ""} {item.targetChunks} 段</Typography.Text>
          </Space>
        </List.Item>} />
    </Space>}
    <details open={historyOpen} onToggle={event => setHistoryOpen(event.currentTarget.open)}>
      <summary>目标配置历史</summary>
      {historyOpen && (history.isError ? <Alert type="error" message="无法读取目标历史，已隐藏旧记录" action={<Button onClick={() => void history.refetch()}>重试</Button>} /> : <>
        <List loading={history.isPending} dataSource={history.data?.items ?? []}
          locale={{ emptyText: <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无已保存目标" /> }}
          renderItem={item => <List.Item key={item.version}><Space direction="vertical" size={2} style={{ overflowWrap: "anywhere" }}>
            <span>V{item.version} · {item.model} · {item.dimensions} 维</span>
            {item.provider && <Typography.Text type="secondary">提供方 {item.provider}</Typography.Text>}
            <Typography.Text type="secondary">{item.createdAt && new Date(item.createdAt).toLocaleString()} · {item.createdBy}</Typography.Text>
          </Space></List.Item>} />
        <Space wrap>
          {before != null && <Button disabled={history.isFetching} onClick={() => setBefore(undefined)}>返回最新目标</Button>}
          {history.data?.nextBefore != null && <Button disabled={history.isFetching} onClick={() => setBefore(history.data!.nextBefore!)}>查看更早目标</Button>}
        </Space>
      </>)}
    </details>
  </Space>;
}
