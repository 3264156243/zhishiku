import { useEffect, useRef, useState } from "react";
import LibraryScopePicker from "../components/LibraryScopePicker";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Alert,
  App,
  Button,
  Checkbox,
  Drawer,
  Tag,
  Empty,
  List,
  Pagination,
  Popover,
  Segmented,
  Select,
  Spin,
} from "antd";
import { FileExcelOutlined, FileImageOutlined, FileMarkdownOutlined, FilePdfOutlined, FilePptOutlined, FileTextOutlined, FileWordOutlined, FilterOutlined, SearchOutlined } from "@ant-design/icons";
import { api, ApiError, json } from "../api";
import PersonalSearch, { FavoriteButton } from "../components/PersonalSearch";
import SearchBox from "../components/SearchBox";
import SearchMatchPreview from "../components/SearchMatchPreview";
import type { Document, Library } from "../api";
import { folderOptions } from "../components/Classification";
import type { Folder, LibraryTag } from "../components/Classification";
import { highlightText } from "../searchMatch";
import "./Search.css";

interface SearchCapabilities {
  engine: string;
  fulltext: boolean;
  ngramTokenSize: number;
  maxQueryCodePoints: number;
  maxPageSize: number;
}
interface SearchItem extends Document {
  snippet: string;
  score: number;
  updatedAt?: string;
  authorName?: string;
  fileType?: string;
  validityState?: string;
  folderName?: string;
  bodyMatch?: boolean;
}
interface SearchResult {
  items: SearchItem[];
  total: number;
  page: number;
  pageSize: number;
  engine: string;
  requestedMode?: string;
  effectiveMode?: string;
  fallbackReason?: string;
  strategy?: string;
  model?: string;
  vectorAttempted?: boolean;
  asOf?: string;
  resolvedLibraries?: number[];
  matches?: Record<string, "KEYWORD" | "SEMANTIC" | "BOTH">;
  rerank?: {requested:boolean;attempted:boolean;applied:boolean;reason:string|null;model:string|null;strategy:string;candidateFingerprint:string|null};
}
const rerankMessages:Record<string,string> = {
  NOT_CONFIGURED:"未配置重排服务，已保留原排序。",SCOPE_NOT_APPROVED:"当前范围未批准使用重排，已保留原排序。",
  CANDIDATE_LIMIT:"本次匹配超过50份资料，已保留原排序；可缩小范围后重试。",
  SORT_OVERRIDE:"当前按更新时间排序，已保留所选顺序。",TEXT_BUDGET:"本次候选片段超出重排处理范围，已保留原排序。",
  TIMEOUT:"重排请求超时，已保留原排序。",BUSY:"重排服务繁忙，已保留原排序。",
  MALFORMED_RESPONSE:"重排响应未通过校验，已保留原排序。",MODEL_UNAVAILABLE:"重排服务暂不可用，已保留原排序。",INTERRUPTED:"重排已中断，已保留原排序。",
};
const methods = [{label:"关键词检索",value:"fulltext"},{label:"精确包含",value:"exact"},{label:"语义检索",value:"semantic"},{label:"混合检索",value:"hybrid"}];
const semanticFallbacks: Record<string,string> = {
  EMPTY_SCOPE:"当前没有可读知识库，已使用关键词检索。",
  HISTORY_MODE:"历史资料使用关键词检索。",
  SCOPE_NOT_APPROVED:"当前范围尚未配置向量检索，已改用关键词检索。",
  CANDIDATE_LIMIT:"当前筛选范围超过200份资料，已改用关键词检索；可缩小范围后重试。",
  NO_CURRENT_INDEX:"当前筛选范围没有可用向量索引，已改用关键词检索。",
  PARTIAL_INDEX:"当前范围的部分向量索引尚未就绪，已改用关键词检索；可缩小范围或联系负责人补建索引。",
  INDEX_CAPACITY:"当前向量候选超过处理上限，已改用关键词检索；可缩小知识库范围后重试。",
  VECTOR_UNAVAILABLE:"向量服务暂不可用，已改用关键词检索。",
};
const validityLabels: Record<string, string> = {
  ACTIVE: "生效中",
  NOT_YET_EFFECTIVE: "未生效",
  EXPIRED: "已过期",
  SUPERSEDED: "已替代",
};
const fileIcons = {
  docx: FileWordOutlined, xlsx: FileExcelOutlined, pptx: FilePptOutlined,
  md: FileMarkdownOutlined, pdf: FilePdfOutlined, png: FileImageOutlined, jpg: FileImageOutlined,
};
function fileIcon(type?: string) {
  const Icon = type && Object.hasOwn(fileIcons, type)
    ? fileIcons[type as keyof typeof fileIcons] : FileTextOutlined;
  return <Icon aria-hidden />;
}
function dateBoundary(value: string, nextDay = false): string | undefined {
  if (!value) return undefined;
  const date = new Date(`${value}T00:00:00`);
  if (nextDay) date.setDate(date.getDate() + 1);
  return Number.isNaN(date.getTime()) ? undefined : date.toISOString();
}
const engineLabels: Record<string, string> = {
  "mysql-ngram": "中文全文检索",
  "mysql-contains-compat": "原词包含匹配",
  "contains-explicit": "精确包含",
  "contains-short-query": "短关键词包含匹配",
  "contains-symbol-query": "符号包含匹配",
  "contains-zero-score": "原词包含匹配",
  "h2-test-double": "测试环境包含匹配",
};
const fallbackDescriptions: Record<string, string> = {
  "mysql-contains-compat": "当前按原词包含匹配，结果仍遵循相同权限和筛选条件。",
  "contains-short-query": "关键词较短，本次按输入文字进行包含匹配。",
  "contains-symbol-query": "本次按输入符号进行包含匹配。",
  "contains-zero-score": "全文未命中，已按原词包含检索。",
  "h2-test-double": "当前环境使用测试匹配，中文全文索引效果需在MySQL环境验证。",
};

export default function Search({
  libraries,
  read,
}: {
  libraries: Library[];
  read: (id: number, match?: { term: string; mode: string }) => void;
}) {
  const { message } = App.useApp();
  const cache = useQueryClient();
  const [query, setQuery] = useState("");
  const [term, setTerm] = useState("");
  const [mode, setMode] = useState("fulltext");
  const [rerank,setRerank]=useState(false);
  const advanced = mode === "semantic" || mode === "hybrid";
  const [scope, setScope] = useState<number[]>([]);
  const libraryId = scope.length === 1 ? scope[0] : undefined;
  const setLibraryId = (id?: number) => setScope(id === undefined ? [] : [id]);
  const [folderId, setFolderId] = useState<number>();
  const [tagId, setTagId] = useState<number>();
  const [fileType, setFileType] = useState<string>();
  const [authorId, setAuthorId] = useState<number>();
  const [updatedStart, setUpdatedStart] = useState("");
  const [updatedEnd, setUpdatedEnd] = useState("");
  const [sort, setSort] = useState("relevance");
  const [includeInactive, setIncludeInactive] = useState(false);
  const invalidDates =
    !!updatedStart && !!updatedEnd && updatedStart > updatedEnd;
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const statisticsRequest=useRef({signature:"",key:crypto.randomUUID()});
  const [inputError, setInputError] = useState("");
  const [filtersOpen, setFiltersOpen] = useState(false);
  function remember(value: string, selectedMode: string, selectedLibraries: number[]) {
    void api("/search/history", json("POST", { query: value, mode: selectedMode, libraryIds: selectedLibraries }))
      .then(() => cache.invalidateQueries({ queryKey: ["personal-search-history"] }))
      .catch(() => message.warning("搜索可继续，本次历史未能保存"));
  }
  function resetFilters() {
    setRerank(false);
    setLibraryId(undefined); setMode("fulltext");
    setFolderId(undefined); setTagId(undefined); setFileType(undefined); setAuthorId(undefined);
    setUpdatedStart(""); setUpdatedEnd(""); setSort("relevance"); setIncludeInactive(false); setPage(1);
  }
  function replay(value: string, selectedMode: string, selectedLibraries: number[]) {
    statisticsRequest.current={signature:"",key:crypto.randomUUID()};
    resetFilters(); setScope(selectedLibraries); setMode(selectedMode); setQuery(value); setTerm(value); setInputError("");
    remember(value, selectedMode, selectedLibraries);
  }
  const capabilities = useQuery({
    queryKey: ["search-capabilities"],
    queryFn: ({ signal }) =>
      api<SearchCapabilities>("/search/capabilities", { signal }),
  });
  const folders = useQuery({
    queryKey: ["folders", libraryId],
    queryFn: ({ signal }) =>
      api<Folder[]>(`/libraries/${libraryId}/folders`, { signal }),
    enabled: libraryId !== undefined,
    retry: false,
  });
  const tags = useQuery({
    queryKey: ["tags", libraryId],
    queryFn: ({ signal }) =>
      api<LibraryTag[]>(`/libraries/${libraryId}/tags`, { signal }),
    enabled: libraryId !== undefined,
    retry: false,
  });
  const authors = useQuery({
    queryKey: ["search-authors", scope, includeInactive],
    queryFn: ({ signal }) => {
      const params = new URLSearchParams({
        includeInactive: String(includeInactive),
      });
      if (libraryId !== undefined) params.set("libraryId", String(libraryId));
      else if (scope.length > 1) params.set("libraryIds", scope.join(","));
      return api<{ id: number; displayName: string }[]>(
        `/search/authors?${params}`,
        { signal },
      );
    },
    retry: false,
    gcTime: 0,
    refetchInterval: 5000,
    refetchOnWindowFocus: "always",
  });
  const scopeUnavailable =
    scope.some(id => !libraries.some(library => library.id === id)) || (scope.length > 0 &&
      [
        ...(libraryId === undefined ? [] : [folders.error, folders.failureReason, tags.error, tags.failureReason]),
        authors.error,
        authors.failureReason,
      ].some(
        (error) =>
          error instanceof ApiError && [403, 404].includes(error.status),
      ));
  const results = useQuery({
    queryKey: [
      "fulltext-search",
      term,
      mode,
      rerank,
      scope,
      folderId,
      tagId,
      page,
      pageSize,
      fileType,
      authorId,
      updatedStart,
      updatedEnd,
      sort,
      includeInactive,
      scopeUnavailable,
    ],
    queryFn: ({ signal }) => {
      const parameters = new URLSearchParams({
        q: term,
        mode,
        page: String(page),
        pageSize: String(pageSize),
        sort,
        includeInactive: String(includeInactive),
      });
      if (libraryId !== undefined)
        parameters.set("libraryId", String(libraryId));
      else if (scope.length > 1)
        parameters.set("libraryIds",scope.join(","));
      if (folderId !== undefined) parameters.set("folderId", String(folderId));
      if (tagId !== undefined) parameters.set("tagId", String(tagId));
      if (fileType) parameters.set("fileType", fileType);
      if (authorId !== undefined) parameters.set("authorId", String(authorId));
      const from = dateBoundary(updatedStart),
        before = dateBoundary(updatedEnd, true);
      if (from) parameters.set("updatedFrom", from);
      if (before) parameters.set("updatedBefore", before);
      if(advanced)parameters.set("rerank",String(rerank));
      const trackingParameters=new URLSearchParams(parameters);
      trackingParameters.delete("page");
      const signature=trackingParameters.toString();
      if(statisticsRequest.current.signature!==signature)statisticsRequest.current={signature,key:crypto.randomUUID()};
      const boundedSignal = AbortSignal.any([signal, AbortSignal.timeout(advanced && rerank ? 20000 : 10000)]);
      const options: RequestInit = advanced ? { ...json("POST", {
        q:term, libraryIds:scope, folderId, tagId, page, pageSize, method:mode, fileType, authorId,
        updatedFrom:from, updatedBefore:before, sort, includeInactive,rerank,
      }), signal: boundedSignal, headers:{"Content-Type":"application/json","X-Statistics-Request-Id":statisticsRequest.current.key} } : { signal: boundedSignal,headers:{"X-Statistics-Request-Id":statisticsRequest.current.key} };
      return api<SearchResult>(advanced ? "/search/retrieval" : `/search/fulltext?${parameters}`, options)
        .catch(error => {
          if (boundedSignal.aborted && !signal.aborted) throw new Error("搜索请求超时，请重试");
          throw error;
        });
    },
    enabled:
      !!term && capabilities.isSuccess && !scopeUnavailable && !invalidDates,
    gcTime: 0,
    retry: false,
    refetchOnWindowFocus: advanced ? false : "always",
    refetchInterval: advanced ? false : 5000,
  });
  const verification = useQuery({
    queryKey:["semantic-search-verification",results.dataUpdatedAt,term,mode,scope,page],
    enabled:advanced && !!term && !!results.data?.resolvedLibraries && !results.isError && !results.isFetching && !scopeUnavailable,
    queryFn:({signal})=>api("/search/retrieval/verify",{
      ...json("POST", { libraryIds:results.data!.resolvedLibraries, versions:Object.fromEntries(results.data!.items.map(i=>[i.id,i.version])), includeInactive }),
      signal:AbortSignal.any([signal,AbortSignal.timeout(4000)]),
    }).then(()=>true),
    retry:false,gcTime:0,refetchInterval:5000,refetchOnWindowFocus:"always",
  });
  function locate(item: SearchItem) {
    const semantic = ["SEMANTIC","BOTH"].includes(results.data?.matches?.[item.id] ?? "");
    read(item.id,item.bodyMatch?{term:semantic?item.snippet:term,mode:semantic?"exact":mode}:undefined);
  }
  const pageOutOfRange =
    results.data !== undefined &&
    page > Math.max(1, Math.ceil(results.data.total / results.data.pageSize));
  useEffect(() => {
    if (pageOutOfRange && !results.isFetching) setPage(1);
  }, [pageOutOfRange, results.isFetching]);
  const engine = results.data?.engine ?? capabilities.data?.engine;
  const caption =
    mode === "exact" ? "按输入文字连续匹配" : mode === "semantic" ? "按含义查找相关资料" : mode === "hybrid" ? "结合关键词和语义查找" : "多个词以空格分隔，同时匹配";
  const activeFilters: { key: string; label: string; clear: () => void }[] = [
    ...(scope.length === 0 ? [] : [{ key: "library", label: scope.length>1 ? `已选 ${scope.length} 个知识库` : libraries.find(item => item.id === libraryId)?.name ?? "知识库范围", clear: () => { setLibraryId(undefined); setFolderId(undefined); setTagId(undefined); setAuthorId(undefined); } }]),
    ...(folderId === undefined ? [] : [{ key: "folder", label: !scopeUnavailable && !folders.isError ? folders.data?.find(item => item.id === folderId)?.name ?? "目录" : "目录", clear: () => setFolderId(undefined) }]),
    ...(tagId === undefined ? [] : [{ key: "tag", label: !scopeUnavailable && !tags.isError ? tags.data?.find(item => item.id === tagId)?.name ?? "标签" : "标签", clear: () => setTagId(undefined) }]),
    ...(fileType ? [{ key: "type", label: fileType.toUpperCase(), clear: () => setFileType(undefined) }] : []),
    ...(authorId === undefined ? [] : [{ key: "author", label: !scopeUnavailable && !authors.isError ? authors.data?.find(item => item.id === authorId)?.displayName ?? "上传人" : "上传人", clear: () => setAuthorId(undefined) }]),
    ...(updatedStart ? [{ key: "from", label: `从 ${updatedStart}`, clear: () => setUpdatedStart("") }] : []),
    ...(updatedEnd ? [{ key: "until", label: `至 ${updatedEnd}`, clear: () => setUpdatedEnd("") }] : []),
    ...(sort === "relevance" ? [] : [{ key: "sort", label: sort === "updated-desc" ? "最近更新优先" : "最早更新优先", clear: () => setSort("relevance") }]),
    ...(includeInactive ? [{ key: "inactive", label: "包含非生效资料", clear: () => { setIncludeInactive(false); setAuthorId(undefined); } }] : []),
    ...(mode === "exact" ? [{ key: "mode", label: "精确包含", clear: () => setMode("fulltext") }] : []),
  ];
  function submit(value: string) {
    if (scopeUnavailable || invalidDates) return;
    const normalized = value.trim();
    const limit = capabilities.data?.maxQueryCodePoints ?? 256;
    setPage(1);
    if (!normalized) {
      setTerm("");
      setInputError("请输入搜索关键词");
      return;
    }
    if ([...normalized].length > limit) {
      setTerm("");
      setInputError(`搜索词最多${limit}个字符`);
      return;
    }
    setInputError("");
    remember(normalized, mode, scope);
    statisticsRequest.current={signature:"",key:crypto.randomUUID()};
    if (normalized === term && page === 1) void results.refetch();
    else setTerm(normalized);
  }
  return (
    <section className="search-page" aria-label="资料搜索">
      <SearchBox
        value={query}
        onChange={(value) => {
          setQuery(value);
          setTerm("");
          setInputError("");
          setPage(1);
        }}
        submit={submit}
        replay={replay}
        scope={scope}
        disabled={scopeUnavailable}
        loading={results.isFetching}
      />
      <div style={{ maxWidth: 420 }}>
        <LibraryScopePicker
          label="搜索知识库"
          libraries={libraries}
          value={scope}
          onChange={(value) => {
            setScope(value);
            setFolderId(undefined);
            setTagId(undefined);
            setAuthorId(undefined);
            setPage(1);
          }}
        />
      </div>
      <div className="search-controls search-method-control">
        <Segmented aria-label="检索方式" options={methods} value={mode} onChange={value=>{setMode(value);setPage(1);}} />
        <span className="search-method-caption">{caption}</span>
        {advanced && <Checkbox checked={rerank} onChange={e=>{setRerank(e.target.checked);setPage(1);}}>结果重排</Checkbox>}
      </div>
      <Button className="search-filter-trigger" icon={<FilterOutlined aria-hidden />} onClick={() => setFiltersOpen(true)}>
        高级筛选{activeFilters.length > 0 && <span className="search-filter-count">{activeFilters.length}</span>}
      </Button>
      <Drawer title="高级筛选" open={filtersOpen} onClose={() => setFiltersOpen(false)} width="min(560px, 100vw)" keyboard={false}
        className="search-filter-panel"
        footer={<div className="search-filter-footer"><Button onClick={resetFilters}>清除筛选条件</Button><Button type="primary" onClick={() => setFiltersOpen(false)}>完成筛选</Button></div>}>
      <div onKeyDown={event => {
        if (event.key === "Escape" && !document.querySelector(".ant-select-dropdown:not(.ant-select-dropdown-hidden)")) {
          event.stopPropagation();
          setFiltersOpen(false);
        }
      }}>
      <div className="search-filters">
        <Select<number>
          aria-label="搜索目录"
          placeholder={
            libraryId === undefined ? "选择单个知识库后筛选目录" : "全部目录"
          }
          allowClear
          disabled={
            libraryId === undefined || folders.isError || scopeUnavailable
          }
          loading={folders.isFetching}
          value={folderId}
          onChange={(value) => {
            setFolderId(value);
            setPage(1);
          }}
          options={scopeUnavailable ? [] : folderOptions(folders.data ?? [])}
        />
        <Select<number>
          aria-label="搜索标签"
          placeholder={
            libraryId === undefined ? "选择单个知识库后筛选标签" : "全部标签"
          }
          allowClear
          disabled={libraryId === undefined || tags.isError || scopeUnavailable}
          loading={tags.isFetching}
          value={tagId}
          onChange={(value) => {
            setTagId(value);
            setPage(1);
          }}
          options={(scopeUnavailable ? [] : (tags.data ?? [])).map((tag) => ({
            value: tag.id,
            label: tag.name,
          }))}
        />
      </div>
      <div className="search-filters search-extra-filters">
        <Select<string>
          aria-label="搜索文件类型"
          placeholder="全部文件类型"
          allowClear
          value={fileType}
          onChange={(value) => {
            setFileType(value);
            setPage(1);
          }}
          options={[
            "txt",
            "md",
            "pdf",
            "docx",
            "xlsx",
            "pptx",
            "png",
            "jpg",
          ].map((value) => ({ value, label: value.toUpperCase() }))}
        />
        <Select<number>
          aria-label="搜索上传人"
          placeholder="全部上传人"
          allowClear
          showSearch
          optionFilterProp="label"
          value={authorId}
          disabled={authors.isError || scopeUnavailable}
          loading={authors.isFetching}
          onChange={(value) => {
            setAuthorId(value);
            setPage(1);
          }}
          options={(scopeUnavailable || authors.isError
            ? []
            : (authors.data ?? [])
          ).map((author) => ({ value: author.id, label: author.displayName }))}
        />
        <Select<string>
          aria-label="搜索排序"
          value={sort}
          onChange={(value) => {
            setSort(value);
            setPage(1);
          }}
          options={[
            { value: "relevance", label: "相关度优先" },
            { value: "updated-desc", label: "最近更新优先" },
            { value: "updated-asc", label: "最早更新优先" },
          ]}
        />
      </div>
      <div className="search-date-filters">
        <label>
          更新起始日
          <input
            className="ant-input"
            aria-label="更新起始日"
            type="date"
            value={updatedStart}
            onChange={(event) => {
              setUpdatedStart(event.target.value);
              setPage(1);
            }}
          />
        </label>
        <label>
          更新结束日
          <input
            className="ant-input"
            aria-label="更新结束日"
            type="date"
            value={updatedEnd}
            onChange={(event) => {
              setUpdatedEnd(event.target.value);
              setPage(1);
            }}
          />
        </label>
        <Checkbox
          checked={includeInactive}
          onChange={(event) => {
            setIncludeInactive(event.target.checked);
            setAuthorId(undefined);
            setPage(1);
          }}
        >
          包含未生效、过期及已替代资料
        </Checkbox>
      </div>
      <p className="search-caption">
        {includeInactive
          ? "包含当前授权范围内的非生效资料，请核对有效状态"
          : "搜索当前已发布、生效中且可访问的资料"}
        。更新日期包含起止日，按本机时区换算。
      </p>
      </div>
      </Drawer>
      {activeFilters.length > 0 && <div className="search-active-filters" aria-label="已启用的搜索条件">
        {activeFilters.map(filter => <Tag key={filter.key} closable onClose={() => { filter.clear(); setPage(1); }}>{filter.label}</Tag>)}
        <Button type="link" size="small" onClick={resetFilters}>清除筛选条件</Button>
      </div>}
      <PersonalSearch read={read} />
      {advanced && results.data?.fallbackReason && !results.isError && !verification.isError && <Alert className="content-alert" type="info" showIcon
        message={semanticFallbacks[results.data.fallbackReason] ?? "本次已改用关键词检索。"} />}
      {advanced && results.data?.rerank?.requested && !results.data.rerank.applied && !results.isError && !verification.isError && rerankMessages[results.data.rerank.reason ?? ""] &&
        <Alert className="content-alert" type="info" showIcon message={rerankMessages[results.data.rerank.reason ?? ""]} />}
      {invalidDates && (
        <Alert
          className="content-alert"
          type="error"
          showIcon
          message="更新结束日不能早于起始日"
        />
      )}
      {authors.isError && !scopeUnavailable && (
        <Alert
          className="content-alert"
          type="error"
          message="上传人选项读取失败，请重试"
          action={
            <Button onClick={() => void authors.refetch()}>
              重试上传人选项
            </Button>
          }
        />
      )}
      {inputError && (
        <Alert
          className="content-alert"
          type="error"
          showIcon
          message={inputError}
        />
      )}
      {capabilities.isError && (
        <Alert
          className="content-alert"
          type="error"
          showIcon
          message="搜索能力读取失败，请重试"
          action={
            <Button onClick={() => void capabilities.refetch()}>重试</Button>
          }
        />
      )}
      {libraryId !== undefined && folders.isError && (
        <Alert
          className="content-alert"
          type="error"
          message={`目录读取失败，${(folders.error as Error).message}`}
        />
      )}
      {libraryId !== undefined && tags.isError && (
        <Alert
          className="content-alert"
          type="error"
          message={`标签读取失败，${(tags.error as Error).message}`}
        />
      )}
      {mode === "fulltext" && engine && fallbackDescriptions[engine] && (
        <Alert
          className="content-alert"
          type="info"
          showIcon
          message={fallbackDescriptions[engine]}
        />
      )}
      {scopeUnavailable ? (
        <Alert
          type="error"
          showIcon
          message="所选知识库的访问范围已变化，请重新选择搜索范围"
          action={
            <Button
              onClick={() => {
                setLibraryId(undefined);
                setFolderId(undefined);
                setTagId(undefined);
                setAuthorId(undefined);
                setPage(1);
              }}
            >
              重选范围
            </Button>
          }
        />
      ) : capabilities.isError || invalidDates ? null : !term ? (
        <div className="empty-panel">
          <SearchOutlined aria-hidden />
          <h3>查找你需要的资料</h3>
          <p>输入关键词，或选择知识库缩小搜索范围。</p>
        </div>
      ) : advanced && verification.isError && !results.isFetching ? (
        <Alert type="warning" showIcon message="搜索结果暂不可核验，请重新搜索。"
          action={<Button onClick={()=>void results.refetch()}>重新搜索</Button>} />
      ) : results.isError ? (
        <Alert
          type="error"
          showIcon
          message={(results.error as Error).message}
          action={
            <Button onClick={() => void results.refetch()}>重新搜索</Button>
          }
        />
      ) : results.isPending || capabilities.isPending || pageOutOfRange ? (
        <div className="search-loading" role="status" aria-label="正在搜索">
          <Spin />
          <p>正在搜索资料</p>
        </div>
      ) : (
        results.data && (
          <>
            <div className="search-result-heading" aria-live="polite">
              <span>找到 {results.data.total} 份资料</span>
              <span className="muted">
                {results.isFetching && <Spin size="small" aria-label="正在更新搜索结果" />} {" "}
                {advanced ? (results.data.effectiveMode==="semantic"?"语义检索":results.data.effectiveMode==="hybrid"?"混合检索":"关键词检索") : (engineLabels[results.data.engine] ?? "资料检索")}
                {results.data.rerank?.applied && <Tag>已重排</Tag>}
                {advanced && <Popover trigger="click" placement="bottom" destroyOnHidden content={<div className="search-retrieval-info">
                  <p>本次使用：{results.data.strategy}</p><p>向量模型：{results.data.model ?? "未调用"}</p>
                  <p>向量请求：{results.data.vectorAttempted?"已尝试":"未发起"}</p>
                  <p>查询时间：{results.data.asOf?new Date(results.data.asOf).toLocaleString():"—"}</p>
                  <p>查询范围：{results.data.resolvedLibraries?.length ?? 0} 个可读知识库</p>
                  <p>结果重排：{results.data.rerank?.applied?"已应用":results.data.rerank?.requested?"保留原排序":"未启用"}</p>
                  {results.data.rerank?.model && <p>重排模型：{results.data.rerank.model}</p>}
                </div>}><Button type="link" size="small">检索信息</Button></Popover>}
              </span>
            </div>
            <List<SearchItem>
              className="search-result-list"
              dataSource={results.data.items}
              locale={{
                emptyText: (
                  <Empty description="没有符合当前条件的资料，试试调整关键词或筛选范围">
                    <Button onClick={resetFilters}>清除筛选条件</Button>
                    <Button type="link" onClick={() => { setQuery(""); setTerm(""); document.querySelector<HTMLInputElement>('[aria-label="搜索关键词"]')?.focus(); }}>修改关键词</Button>
                  </Empty>
                ),
              }}
              renderItem={(item) => (
                <List.Item>
                  <article className="search-result" aria-label={item.title}>
                    <div className="search-result-main">
                      <Button
                        aria-label={item.title}
                        title={item.filename}
                        className="document-link"
                        type="link"
                        icon={fileIcon(item.fileType)}
                        onClick={() => locate(item)}
                      >
                        <span className="search-result-title">{highlightText(item.title, term, mode)}</span>
                      </Button>
                      {item.bodyMatch && <SearchMatchPreview id={item.id} version={item.version} title={item.title}
                        snippet={item.snippet} term={term} mode={mode} locate={() => locate(item)}
                        label={results.data.matches?.[item.id]==="SEMANTIC"?"语义匹配":results.data.matches?.[item.id]==="BOTH"?"混合命中":"正文命中"} />}
                      <div className="search-favorite-action"><FavoriteButton id={item.id} title={item.title} /></div>
                    </div>
                    <div className="search-result-metadata">
                      <span>{item.fileType?.toUpperCase() || "文件"}</span>
                      <span className="search-result-location">
                        {libraries.find((library) => library.id === item.libraryId)?.name ?? "已授权知识库"}
                        {item.folderName ? " / " + item.folderName : ""}
                      </span>
                      {item.validityState && item.validityState !== "ACTIVE" && (
                        <Tag color="orange">{validityLabels[item.validityState] ?? item.validityState}</Tag>
                      )}
                      {item.updatedAt && (
                        <time dateTime={item.updatedAt}>
                          {new Date(item.updatedAt).toLocaleDateString()}
                        </time>
                      )}
                    </div>
                  </article>
                </List.Item>
              )}
            />
            {results.data.total > 0 && (
              <Pagination
                className="search-pagination"
                current={results.data.page}
                total={results.data.total}
                pageSize={results.data.pageSize}
                pageSizeOptions={[10, 20, 50].filter(
                  (size) => size <= (capabilities.data?.maxPageSize ?? 50),
                )}
                showSizeChanger
                responsive
                onChange={(nextPage, nextSize) => {
                  setPage(nextSize === pageSize ? nextPage : 1);
                  setPageSize(nextSize);
                }}
              />
            )}
          </>
        )
      )}
    </section>
  );
}
