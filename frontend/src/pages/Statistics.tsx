import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Alert,
  Button,
  Collapse,
  Empty,
  Segmented,
  Select,
  Skeleton,
  Space,
  Table,
  Tabs,
  Tag,
} from "antd";
import { ReloadOutlined } from "@ant-design/icons";
import { api } from "../api";
import "./Statistics.css";

type Library = { id: number; name: string; state: string };
type LibraryAssets = Library & {
  documents: number;
  published: number;
  pending: number;
  drafts: number;
  effective: number;
  failed: number;
  bytes: number;
  recent: number;
};
type Assets = {
  asOf: string;
  from: string;
  timezone: string;
  days: number;
  libraries: number;
  documents: number;
  published: number;
  pending: number;
  drafts: number;
  effective: number;
  failed: number;
  bytes: number;
  recent: number;
  processing: Record<string, number>;
  validity: Record<string, number>;
  trend: { date: string; documents: number }[];
  items: LibraryAssets[];
};
type UsageDay = {
  date: string;
  searches: number;
  zeroResults: number;
  questions: number;
  citedQuestions: number;
};
type Usage = {
  asOf: string;
  from: string;
  collectionStartedAt: string;
  timezone: string;
  days: number;
  libraries: number;
  searches: number;
  zeroResults: number;
  questions: number;
  citedQuestions: number;
  dailyActive: number;
  weeklyActive: number;
  monthlyActive: number;
  trend: UsageDay[];
};
const processing: Record<string, string> = {
  READY: "完成",
  QUEUED: "排队",
  RUNNING: "处理中",
  FAILED: "失败",
  OTHER: "其他",
};
const validity: Record<string, string> = {
  ACTIVE: "有效",
  FUTURE: "未生效",
  EXPIRED: "已到期",
  SUPERSEDED: "已替代",
  NOT_READY: "发布但未就绪",
  UNPUBLISHED: "未发布",
};
function bytes(value: number) {
  const unit =
    value < 1024
      ? [1, "B"]
      : value < 1048576
        ? [1024, "KiB"]
        : value < 1073741824
          ? [1048576, "MiB"]
          : [1073741824, "GiB"];
  return (
    new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 1 }).format(
      value / Number(unit[0]),
    ) +
    " " +
    unit[1]
  );
}
function rate(n: number, d: number) {
  return d ? `${((100 * n) / d).toFixed(1)}%` : "—";
}
function collectionDate(value: string) {
  const parts = new Intl.DateTimeFormat("zh-CN", {
    timeZone: "Asia/Shanghai",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  }).formatToParts(new Date(value));
  return ["year", "month", "day"]
    .map((type) => parts.find((p) => p.type === type)?.value ?? "")
    .join("-");
}
function Breakdown({
  title,
  data,
  labels,
}: {
  title: string;
  data: Record<string, number>;
  labels: Record<string, string>;
}) {
  const total = Object.values(data).reduce((a, b) => a + b, 0);
  return (
    <section className="statistics-breakdown">
      <h2>{title}</h2>
      <dl>
        {Object.entries(data).map(([key, value]) => (
          <div key={key}>
            <dt>{labels[key] ?? key}</dt>
            <dd>
              <span className="statistics-bar" aria-hidden>
                <span
                  style={{ width: `${total ? (100 * value) / total : 0}%` }}
                />
              </span>
              <span>{value.toLocaleString()}</span>
            </dd>
          </div>
        ))}
      </dl>
    </section>
  );
}
export default function Statistics() {
  const [tab, setTab] = useState("assets"),
    [libraryId, setLibraryId] = useState<number>(),
    [days, setDays] = useState(30),
    [q, setQ] = useState(""),
    [before, setBefore] = useState<number>(),
    [previous, setPrevious] = useState<Library[]>([]);
  const directory = useQuery({
    queryKey: ["statistics-libraries", q, before],
    queryFn: ({ signal }) =>
      api<{ items: Library[]; nextBefore: number | null }>(
        `/statistics/libraries?q=${encodeURIComponent(q)}${before ? `&before=${before}` : ""}`,
        { signal },
      ),
    retry: false,
    gcTime: 0,
  });
  const choices = directory.isError
    ? []
    : [
        ...new Map(
          [...previous, ...(directory.data?.items ?? [])].map((l) => [l.id, l]),
        ).values(),
      ];
  const suffix = `?days=${days}${libraryId ? `&libraryId=${libraryId}` : ""}`;
  const assets = useQuery({
    queryKey: ["statistics-assets", libraryId, days],
    queryFn: ({ signal }) =>
      api<Assets>("/statistics/assets" + suffix, { signal }),
    enabled: tab === "assets",
    retry: false,
    gcTime: 0,
    refetchInterval: 60000,
  });
  const usage = useQuery({
    queryKey: ["statistics-usage", libraryId, days],
    queryFn: ({ signal }) =>
      api<Usage>("/statistics/usage" + suffix, { signal }),
    enabled: tab === "usage",
    retry: false,
    gcTime: 0,
    refetchInterval: 60000,
  });
  const query = tab === "assets" ? assets : usage,
    asset = assets.isError ? undefined : assets.data,
    activity = usage.isError ? undefined : usage.data,
    data = query.isError ? undefined : query.data;
  const selected = asset?.items.find((l) => l.id === libraryId);
  const collectedFrom = activity
    ? collectionDate(activity.collectionStartedAt)
    : "";
  const measured = (value: number, day: UsageDay) =>
    day.date < collectedFrom ? "未采集" : value.toLocaleString();
  const options = [
    ...choices.map((l) => ({ value: l.id, label: l.name })),
    ...(libraryId && !choices.some((l) => l.id === libraryId)
      ? [
          {
            value: libraryId,
            label: selected?.name ?? `已选知识库 #${libraryId}`,
          },
        ]
      : []),
  ];
  return (
    <section className="knowledge-statistics" aria-label="知识库统计">
      <div className="statistics-toolbar">
        <Space wrap>
          <Select
            aria-label="统计知识库"
            allowClear
            showSearch
            filterOption={false}
            placeholder="全部有管理权及阅读权的库"
            value={libraryId}
            options={options}
            loading={directory.isFetching}
            onSearch={(value) => {
              setQ(value);
              setBefore(undefined);
              setPrevious([]);
            }}
            onChange={setLibraryId}
          />
          <Segmented
            aria-label="统计周期"
            value={days}
            onChange={(v) => setDays(Number(v))}
            options={[
              { value: 7, label: "近7天" },
              { value: 30, label: "近30天" },
              { value: 90, label: "近90天" },
            ]}
          />
        </Space>
        <Button
          aria-label="刷新统计"
          icon={<ReloadOutlined aria-hidden />}
          loading={query.isFetching}
          onClick={() => {
            void query.refetch();
            void directory.refetch();
          }}
        >
          刷新统计
        </Button>
      </div>
      {directory.data?.nextBefore && !directory.isError && (
        <Button
          size="small"
          type="link"
          onClick={() => {
            setPrevious(choices);
            setBefore(directory.data!.nextBefore!);
          }}
        >
          载入更多知识库
        </Button>
      )}
      {directory.isError && (
        <Alert
          type="warning"
          showIcon
          message="知识库筛选加载失败，旧候选已隐藏"
          action={
            <Button onClick={() => void directory.refetch()}>重试</Button>
          }
        />
      )}
      <Tabs
        activeKey={tab}
        onChange={setTab}
        items={[
          { key: "assets", label: "知识资产" },
          { key: "usage", label: "检索与问答" },
        ]}
      />
      {query.isError && (
        <Alert
          type="error"
          showIcon
          message="统计读取失败，旧数据已隐藏"
          description={(query.error as Error).message}
          action={
            <Button onClick={() => void query.refetch()}>重新读取</Button>
          }
        />
      )}
      {query.isPending && !query.isError && <Skeleton active />}
      {data && (
        <p className="statistics-timestamp">
          {data.libraries} 个有权知识库 · 更新于{" "}
          {new Date(data.asOf).toLocaleString("zh-CN", {
            timeZone: "Asia/Shanghai",
          })}{" "}
          · {data.timezone}
        </p>
      )}
      {!query.isError && data?.libraries === 0 && (
        <Empty description="暂无同时拥有管理权和阅读权的知识库" />
      )}
      {tab === "assets" && asset && !assets.isError && asset.libraries > 0 && (
        <>
          <dl className="statistics-summary" aria-label="资产汇总">
            {[
              ["可见资料", asset.documents.toLocaleString()],
              ["已发布且有效", asset.effective.toLocaleString()],
              ["处理失败", asset.failed.toLocaleString()],
              ["可见原件大小", bytes(asset.bytes)],
              [`近${days}天新增`, asset.recent.toLocaleString()],
            ].map(([label, value]) => (
              <div key={label}>
                <dt>{label}</dt>
                <dd>{value}</dd>
              </div>
            ))}
          </dl>
          <div className="statistics-columns">
            <Breakdown
              title="发布状态"
              data={{
                DRAFT: asset.drafts,
                PENDING: asset.pending,
                PUBLISHED: asset.published,
              }}
              labels={{ DRAFT: "草稿", PENDING: "待审核", PUBLISHED: "已发布" }}
            />
            <Breakdown
              title="处理状态"
              data={asset.processing}
              labels={processing}
            />
            <Breakdown
              title="有效性分布"
              data={asset.validity}
              labels={validity}
            />
          </div>
          <section className="statistics-table">
            <h2>按知识库盘点</h2>
            <Table<LibraryAssets>
              rowKey="id"
              dataSource={asset.items}
              pagination={{ pageSize: 10, hideOnSinglePage: true }}
              scroll={{ x: 820 }}
              columns={[
                {
                  title: "知识库",
                  render: (_, l) => (
                    <>
                      <strong>{l.name}</strong>
                      {l.state === "ARCHIVED" && <Tag>已归档</Tag>}
                    </>
                  ),
                },
                { title: "资料", dataIndex: "documents" },
                {
                  title: "草稿 / 待审核 / 发布",
                  render: (_, l) =>
                    `${l.drafts} / ${l.pending} / ${l.published}`,
                },
                { title: "发布且有效", dataIndex: "effective" },
                { title: "处理失败", dataIndex: "failed" },
                { title: "原件大小", render: (_, l) => bytes(l.bytes) },
                { title: `近${days}天新增`, dataIndex: "recent" },
                {
                  title: "操作",
                  render: (_, l) => (
                    <Button size="small" onClick={() => setLibraryId(l.id)}>
                      查看统计
                    </Button>
                  ),
                },
              ]}
            />
          </section>
          <Collapse
            className="statistics-details"
            items={[
              {
                key: "trend",
                label: `近${days}天新增明细`,
                children: (
                  <Table
                    rowKey="date"
                    size="small"
                    dataSource={[...asset.trend].reverse()}
                    pagination={{ pageSize: 10 }}
                    columns={[
                      { title: "日期", dataIndex: "date" },
                      { title: "当前仍可见的新增资料", dataIndex: "documents" },
                    ]}
                  />
                ),
              },
              {
                key: "definition",
                label: "统计口径",
                children: (
                  <div className="statistics-definition">
                    <p>
                      这是当前权限下的资产快照，不是全企业资产总量。发布、处理和有效性是三个独立维度，各自之和均为可见资料数。归档库仍计入；回收站、被白名单或来源权限排除的资料不计入。
                    </p>
                    <p>
                      有效资料须已发布、处理就绪、生效且未到期、未被有效资料替代。原件大小为当前可见文件的逻辑大小，不等于服务器磁盘占用，不含历史修订或回收站。新增按创建时间和当前可见状态统计，删除或撤权后会变化。
                    </p>
                  </div>
                ),
              },
            ]}
          />
        </>
      )}
      {tab === "usage" &&
        activity &&
        !usage.isError &&
        activity.libraries > 0 && (
          <>
            <p className="statistics-collection">
              记录始于{" "}
              {new Date(activity.collectionStartedAt).toLocaleString("zh-CN", {
                timeZone: "Asia/Shanghai",
              })}
              ，开始当天仅覆盖启用后的时段，此前日期显示“未采集”。只展示汇总，不展示员工身份、搜索词、问题正文或个人会话。
            </p>
            <dl className="statistics-summary" aria-label="检索问答汇总">
              {[
                ["指定库检索请求", activity.searches.toLocaleString()],
                ["零结果占比", rate(activity.zeroResults, activity.searches)],
                ["已保存问答轮次", activity.questions.toLocaleString()],
                [
                  "创建时有引用",
                  `${activity.citedQuestions} / ${activity.questions}`,
                ],
              ].map(([label, value]) => (
                <div key={label}>
                  <dt>{label}</dt>
                  <dd>{value}</dd>
                </div>
              ))}
            </dl>
            <section className="statistics-activity">
              <h2>检索与问答活跃账号</h2>
              <dl>
                {[
                  ["今日", activity.dailyActive],
                  ["近7个自然日", activity.weeklyActive],
                  ["近30个自然日", activity.monthlyActive],
                ].map(([label, value]) => (
                  <div key={label}>
                    <dt>{label}</dt>
                    <dd>{value}</dd>
                  </div>
                ))}
              </dl>
            </section>
            <section className="statistics-table">
              <h2>每日汇总</h2>
              <Table<UsageDay>
                rowKey="date"
                dataSource={[...activity.trend].reverse()}
                pagination={{ pageSize: 10 }}
                scroll={{ x: 560 }}
                columns={[
                  { title: "日期", dataIndex: "date" },
                  {
                    title: "指定库检索",
                    dataIndex: "searches",
                    render: measured,
                  },
                  {
                    title: "零结果",
                    dataIndex: "zeroResults",
                    render: measured,
                  },
                  {
                    title: "问答轮次",
                    dataIndex: "questions",
                    render: measured,
                  },
                  {
                    title: "创建时有引用",
                    dataIndex: "citedQuestions",
                    render: measured,
                  },
                ]}
              />
            </section>
            <Collapse
              className="statistics-details"
              items={[
                {
                  key: "definition",
                  label: "采集范围与统计口径",
                  children: (
                    <div className="statistics-definition">
                      <p>
                        检索仅记录明确选择单个知识库的网页搜索第一页请求；主动重新提交或改变条件计为新请求，同一次检索的自动刷新不增加计数。不计全局搜索、后续翻页、自动建议、问答内部检索及开放API检索。零结果为当次授权检索总数为0。
                      </p>
                      <p>
                        问答计入启用统计后保存的网页及API轮次，同一请求重放不重复计数。清理会话会同步移除其轮次统计。引用表示创建时存在引用，不等于答案正确、资料当前仍有效或员工满意。
                      </p>
                      <p>
                        活跃账号按这些留存的检索与问答记录去重，分别覆盖今日及近7/30个上海自然日，不等于全站登录或阅读活跃。本页为实时汇总，不自动收集或展示员工输入的搜索词、问题正文及个人会话。
                      </p>
                    </div>
                  ),
                },
              ]}
            />
          </>
        )}
    </section>
  );
}
