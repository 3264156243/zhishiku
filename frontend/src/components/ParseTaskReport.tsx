import { Alert, Button, Drawer, Empty, Space, Spin, Table, Tag } from "antd";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { api } from "../api";
import { parseStates } from "../labels";

interface PageResult { page: number; state: "TEXT" | "NO_TEXT" | "FAILED"; code?: string }
interface Report { task: { title: string; filename: string; state: string; errorMessage?: string }; pages: PageResult[]; collected: boolean }

export default function ParseTaskReport({ taskId, documentId }: { taskId?: number; documentId?: number }) {
  const [open, setOpen] = useState(false);
  const [failedOnly, setFailedOnly] = useState(false);
  const query = useQuery({
    queryKey: ["parse-report", taskId, documentId],
    queryFn: async ({ signal }) => {
      const task = taskId ? { id: taskId } : await api<{ id: number } | null>(`/documents/${documentId}/processing-task`, { signal });
      return task ? api<Report>(`/tasks/${task.id}/report`, { signal }) : null;
    },
    enabled: open, refetchInterval: open ? 2000 : false, retry: false, gcTime: 0,
  });
  const data = query.isError ? undefined : query.data;
  const failed = data?.pages.filter(page => page.state === "FAILED").length ?? 0;
  return <>
    <Button onClick={() => { setFailedOnly(false); setOpen(true); }}>处理报告</Button>
    <Drawer title="解析处理报告" width="min(680px, 100vw)" open={open} onClose={() => setOpen(false)} destroyOnHidden>
      {query.isError ? <Alert type="error" showIcon message="处理报告暂不可用，资料状态或权限可能已变化" action={<Button onClick={() => void query.refetch()}>重试</Button>} />
        : query.isLoading ? <Spin /> : !data ? <Empty description="暂无处理任务" /> : <>
          <h3 style={{ overflowWrap: "anywhere" }}>{data.task.title}</h3>
          <Tag>{parseStates[data.task.state] ?? data.task.state}</Tag>
          {data.task.errorMessage && <Alert type="warning" showIcon message={data.task.errorMessage} style={{ marginBlock: 16 }} />}
          {data.collected ? <>
            <p>共 {data.pages.length} 页 · 已提取文字 {data.pages.filter(page => page.state === "TEXT").length} 页 · 无可识别文字 {data.pages.filter(page => page.state === "NO_TEXT").length} 页 · 失败 {failed} 页</p>
            {failed > 0 && <><Tag color="warning">{failed < data.pages.length ? "部分页面处理成功" : "全部页面处理失败"}</Tag><p>本次提取未写入正式正文和索引，对应资料或修订不能发布。可查看或下载原文件核对，修复后重新导入；重新处理会重跑整份文件。</p></>}
            <Space style={{ marginBottom: 16 }}><Button type={failedOnly ? "primary" : "default"} disabled={!failed} onClick={() => setFailedOnly(!failedOnly)}>{failedOnly ? "显示全部页面" : "只看失败页"}</Button></Space>
            <Table<PageResult> size="small" rowKey="page" dataSource={data.pages.filter(page => !failedOnly || page.state === "FAILED")} pagination={{ pageSize: 20, showSizeChanger: false }} columns={[
              { title: "页码", dataIndex: "page", render: page => `第${page}页` },
              { title: "结果", dataIndex: "state", render: state => <Tag color={state === "FAILED" ? "error" : state === "TEXT" ? "success" : "default"}>{state === "FAILED" ? "未完成" : state === "TEXT" ? "已提取文字" : "无可识别文字"}</Tag> },
              { title: "说明", render: (_, page) => page.state !== "FAILED" ? "—" : page.code === "IMAGE_LIMIT" ? "页面尺寸超出处理上限" : "页面结构或识别异常，请核对原件" },
            ]} />
          </> : <p>本次任务未采集页级报告。旧任务、尚未完成的任务及非 PDF 格式可能没有页级报告。</p>}
        </>}
    </Drawer>
  </>;
}
