import { Button, Space, Tag } from "antd";
import "./ConversationEvidence.css";

export type EvidenceAssessment = {
  state: "NO_EVIDENCE" | "RETRIEVED" | "PARTIALLY_UNAVAILABLE" | "UNAVAILABLE";
  selectedCount: number;
  availableCount: number;
  matchedAtRetrieval: number | null;
  selectionLimited: boolean | null;
  conflictAssessment: string;
};
const labels = {
  NO_EVIDENCE: "未找到证据",
  RETRIEVED: "检索到可用摘录",
  PARTIALLY_UNAVAILABLE: "部分历史引用不可用",
  UNAVAILABLE: "历史引用全部不可用",
};
export function ConversationEvidence({
  assessment,
  retryOf,
  retry,
  edit,
  disabled,
}: {
  assessment: EvidenceAssessment;
  retryOf?: number;
  retry?: () => void;
  edit?: () => void;
  disabled: boolean;
}) {
  const unavailable =
    assessment.state === "UNAVAILABLE" ||
    assessment.state === "PARTIALLY_UNAVAILABLE";
  const empty = assessment.state === "NO_EVIDENCE";
  return (
    <section
      className={`conversation-evidence-status ${unavailable ? "evidence-warning" : ""}`}
      aria-label="回答证据状态"
    >
      {!empty && <>
      <h4>{labels[assessment.state]}</h4>
        <p>
          本轮保存 {assessment.selectedCount} 份资料摘录，当前可用{" "}
          {assessment.availableCount} 份。
        </p>
      {unavailable && (
        <p>
          来源权限、有效期、版本或替代关系变化均可能使历史引用不可用。旧回答已隐藏，剩余可用摘录仅供核对。
        </p>
      )}
      {assessment.matchedAtRetrieval !== null ? (
        <p>
          检索当时有权访问且有效的命中资料共 {assessment.matchedAtRetrieval}{" "}
          份。
          {assessment.selectionLimited
            ? "本轮按配置条数及上下文预算保留部分资料摘录，可调整关键词进一步查找。"
            : ""}
          这不是当前的搜索结果数量。
        </p>
      ) : (
        !unavailable && (
          <p>这条历史记录未采集完整命中数，当前仅核对已保存的摘录。</p>
        )
      )}
      <p className="evidence-limitation">
        本轮按所用检索配置选取资料摘录。尚未判断资料能否充分回答问题，也未进行语义冲突判断，请核对原文及适用范围。
      </p>
      </>}
      {retryOf && <Tag>重新检索自第 {retryOf} 轮</Tag>}
      {retry && edit && (
        <>
          <Space wrap>
            <Button aria-label="重新检索此问题" disabled={disabled} onClick={retry}>
              重新检索此问题
            </Button>
            <Button disabled={disabled} onClick={edit}>
              调整问题后检索
            </Button>
          </Space>
          {!empty && <p className="evidence-limitation">
            重新检索会追加一轮，保留本轮引用与反馈。归档或达到50轮时，请恢复会话或新建会话。
          </p>}
        </>
      )}
    </section>
  );
}
