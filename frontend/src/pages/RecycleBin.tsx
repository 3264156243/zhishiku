import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { App, Alert, Button, Popconfirm, Table } from "antd";
import { api, json } from "../api";
interface RecycledLibrary {
  id: number;
  name: string;
  version: number;
  deletedAt: string;
  usedBytes: number;
  restoreUntil: string;
  restorable: boolean;
  restoreState: "ACTIVE" | "ARCHIVED";
}
export default function RecycleBin() {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const [restoring, setRestoring] = useState<number>();
  const libraries = useQuery({
    queryKey: ["recycled-libraries"],
    queryFn: ({ signal }) => api<RecycledLibrary[]>("/libraries/recycle-bin", { signal }),
    retry: false,
    refetchInterval: 5000,
    gcTime: 0,
  });
  return (
    <>
      <Alert
        type="info"
        showIcon
        message="这里显示你可管理的已删除知识库。恢复期限以服务器为准，恢复后继续按当前权限访问资料。"
        className="content-alert"
      />
      {libraries.isError && (
        <Alert type="error" message={(libraries.error as Error).message} />
      )}
      <Table
        rowKey="id"
        loading={libraries.isLoading}
        dataSource={libraries.isError ? [] : libraries.data}
        scroll={{ x: 800 }}
        columns={[
          { title: "知识库", dataIndex: "name", width: 150, fixed: "left" },
          {
            title: "占用容量",
            dataIndex: "usedBytes",
            render: (value) => `${(value / 1048576).toFixed(2)} MiB`,
          },
          {
            title: "删除时间",
            dataIndex: "deletedAt",
            render: (value) => new Date(value).toLocaleString("zh-CN"),
          },
          {
            title: "恢复截止时间",
            dataIndex: "restoreUntil",
            render: (value: string) => value ? new Date(value).toLocaleString("zh-CN") : "暂无法确认",
          },
          {
            title: "状态",
            render: (_, library) => library.restorable ? "可恢复" : library.restoreUntil ? "已过恢复期限" : "待核对",
          },
          {
            title: "操作",
            width: 120,
            fixed: "right",
            render: (_, library) => (
              <Popconfirm
                title="恢复知识库及其成员授权？"
                description={library.restoreState === "ARCHIVED" ? "恢复为归档状态，资料按权限只读。" : "恢复为活动状态，原有独立删除的资料继续保留在回收站。"}
                disabled={!library.restorable || restoring !== undefined}
                onConfirm={async () => {
                  setRestoring(library.id);
                  try {
                    await api(
                      `/libraries/${library.id}/lifecycle`,
                      json("POST", {
                        action: "restore",
                        version: library.version,
                      }),
                    );
                    await cache.invalidateQueries();
                    message.success("知识库已恢复");
                  } catch (error) {
                    message.error((error as Error).message);
                    await libraries.refetch();
                  } finally {
                    setRestoring(undefined);
                  }
                }}
              >
                <Button type="link" disabled={!library.restorable || restoring !== undefined} loading={restoring === library.id}>恢复知识库</Button>
              </Popconfirm>
            ),
          },
        ]}
      />
    </>
  );
}
