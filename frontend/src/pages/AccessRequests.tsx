import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Checkbox, Descriptions, Form, Input, InputNumber, Modal, Popconfirm, Select, Space, Table, Tabs, Tag } from "antd";
import { api, json, type Library } from "../api";
import useDraftProtection from "../components/useDraftProtection";
import "./AccessRequests.css";

interface RequestRecord { id:number; libraryId:number; libraryName:string; applicantId:number; applicantName:string; requestedPermissions:string[]; durationDays:number; reason:string; state:string; version:number; grantedPermissions:string[]; approvedAt:string|null; expiresAt:string|null; comment:string|null; reviewerName:string|null; revocationComment:string|null; serverTime:string }
interface Page { items:RequestRecord[]; nextBefore:number|null }
interface Target { libraryId:number; libraryName:string; permissions:string[]; maxDurationDays:number }
const permissionLabels:Record<string,string> = { READ:"阅读", EDIT:"编辑", DOWNLOAD:"下载" };
const states:Record<string,string> = { PENDING:"待审批", APPROVED:"已批准", REJECTED:"已拒绝", WITHDRAWN:"已撤回", REVOKED:"已撤销", EXPIRED:"已到期" };
const time=(value:string|null)=>value?new Date(value).toLocaleString():"—";

export default function AccessRequests({ userId, onDirtyChange, initialView="mine", initialLibraryId, initialRequestId }: { userId:number; onDirtyChange?:(dirty:boolean)=>void; initialView?:"mine"|"incoming"; initialLibraryId?:number; initialRequestId?:number }) {
  const { message, modal }=App.useApp(), cache=useQueryClient();
  const [tab,setTab]=useState<string>(initialView), [libraryId,setLibraryId]=useState<number|undefined>(initialLibraryId), [scope,setScope]=useState("PENDING");
  const [cursors,setCursors]=useState<(number|undefined)[]>([undefined]);
  const [createOpen,setCreateOpen]=useState(false), [dirty,setDirty]=useState(false), [busy,setBusy]=useState(false), [error,setError]=useState("");
  const [target,setTarget]=useState<Target>(), [decision,setDecision]=useState<{item:RequestRecord;action:"approve"|"reject"|"revoke"}>();
  const [form]=Form.useForm(), [reviewForm]=Form.useForm();
  const [detailId,setDetailId]=useState<number>();
  useDraftProtection(dirty,onDirtyChange);
  const manageable=useQuery({queryKey:["manageable-libraries"],queryFn:({signal})=>api<Library[]>("/libraries/manageable",{signal}),retry:false,refetchInterval:5000});
  const libraries=manageable.isError?[]:manageable.data??[];
  useEffect(()=>{
    setTab(initialView);setLibraryId(initialLibraryId);setCursors([undefined]);setScope("PENDING");
    setCreateOpen(false);setDecision(undefined);setDetailId(undefined);setTarget(undefined);setDirty(false);setError("");form.resetFields();reviewForm.resetFields();
  },[initialView,initialLibraryId,initialRequestId,form,reviewForm]);
  const path=tab==="mine"?"/access-requests/mine":libraryId?`/libraries/${libraryId}/access-requests?state=${scope}`:"/access-requests/incoming";
  const requests=useQuery({queryKey:["access-requests",tab,libraryId,scope,cursors.at(-1)],queryFn:({signal})=>api<Page>(path+(cursors.at(-1)?`${path.includes("?")?"&":"?"}before=${cursors.at(-1)}`:""),{signal}),retry:false,gcTime:0,refetchInterval:5000});
  const data=requests.isError?undefined:requests.data;
  const detail=data?.items.find(item=>item.id===detailId);
  function close() { if(busy)return; const finish=()=>{setCreateOpen(false);setDecision(undefined);setTarget(undefined);setDirty(false);setError("");form.resetFields();reviewForm.resetFields();}; if(dirty)modal.confirm({title:"放弃尚未提交的申请或审批意见？",okText:"放弃修改",cancelText:"继续编辑",onOk:finish});else finish(); }
  async function mutate(work:()=>Promise<unknown>,success:string) { setBusy(true);setError("");try{await work();setDirty(false);setCreateOpen(false);setDecision(undefined);setTarget(undefined);form.resetFields();reviewForm.resetFields();await cache.invalidateQueries();message.success(success);}catch(e){setError((e as Error).message);message.error((e as Error).message);}finally{setBusy(false);} }
  function begin(item:RequestRecord,action:"approve"|"reject"|"revoke") {setError("");setDirty(false);setDecision({item,action});reviewForm.setFieldsValue({permissions:item.requestedPermissions,durationDays:item.durationDays,comment:""});}
  return <section className="access-requests-page">
    <div className="access-requests-heading"><p className="muted">使用知识库管理者提供的申请码申请限时访问。到期时间以服务器为准。</p><Button type="primary" onClick={()=>{setError("");setTarget(undefined);setDirty(false);form.resetFields();setCreateOpen(true);}}>申请访问</Button></div>
    <Tabs activeKey={tab} onChange={value=>{setTab(value);setCursors([undefined]);}} items={[{key:"mine",label:"我的申请"},{key:"incoming",label:"待我审批"}]}/>
    {manageable.isError&&<Alert type="warning" showIcon message="知识库筛选目录暂不可用，可继续查看全局待审批列表" action={<Button onClick={()=>void manageable.refetch()}>重试</Button>}/>}
    {tab==="incoming"&&<Space wrap className="access-request-filters"><Select aria-label="审批知识库" allowClear placeholder="全部有权待审批申请" value={libraryId} options={[...libraries.map(l=>({value:l.id,label:l.name})),...(libraryId&&!libraries.some(l=>l.id===libraryId)?[{value:libraryId,label:`目标知识库 #${libraryId}`}]:[])]} onChange={id=>{setLibraryId(id);setCursors([undefined]);setScope("PENDING");}}/>{libraryId?<Select aria-label="申请状态" value={scope} options={[{value:"PENDING",label:"待审批"},{value:"ALL",label:"全部状态"}]} onChange={s=>{setScope(s);setCursors([undefined]);}}/>:<span className="muted">全局列表仅包含可由你审批的待处理申请；选库可查看历史。</span>}</Space>}
    {requests.isError&&<Alert type="error" showIcon message="申请记录读取失败，旧记录已隐藏" action={<Button onClick={()=>void requests.refetch()}>重试</Button>}/>}
    <Table<RequestRecord> rowKey="id" loading={requests.isFetching} dataSource={data?.items??[]} pagination={false} scroll={{x:760}} rowClassName={r=>r.id===initialRequestId?"access-request-focused":""} locale={{emptyText:"暂无申请记录"}} columns={[
      {title:"知识库 / 申请人",render:(_,r)=><><strong>{r.libraryName}</strong><div className="muted">{r.applicantName}</div></>},
      {title:"申请权限",render:(_,r)=><Space wrap>{r.requestedPermissions.map(p=><Tag key={p}>{permissionLabels[p]??p}</Tag>)}<span>{r.durationDays} 天</span></Space>},
      {title:"状态",render:(_,r)=><Tag>{states[r.state]??r.state}</Tag>},
      {title:"授权到期",render:(_,r)=>time(r.expiresAt)},
      {title:"操作",render:(_,r)=><Space wrap><Button size="small" onClick={()=>setDetailId(r.id)}>详情</Button>
        {tab==="mine"&&r.state==="PENDING"&&<Popconfirm title="撤回这份访问申请？" onConfirm={()=>mutate(()=>api(`/access-requests/${r.id}/withdraw`,json("POST",{version:r.version})),"申请已撤回")}><Button size="small" disabled={busy}>撤回</Button></Popconfirm>}
        {tab==="incoming"&&r.state==="PENDING"&&r.applicantId!==userId&&<><Button size="small" onClick={()=>begin(r,"approve")}>审批</Button><Button size="small" onClick={()=>begin(r,"reject")}>拒绝</Button></>}
        {tab==="incoming"&&r.state==="PENDING"&&r.applicantId===userId&&<span className="muted">本人申请须由其他管理者审批</span>}
        {tab==="incoming"&&r.state==="APPROVED"&&<Button size="small" danger onClick={()=>begin(r,"revoke")}>撤销授权</Button>}
      </Space>},
    ]}/>
    <Space className="access-request-pagination"><Button disabled={cursors.length===1||requests.isFetching} onClick={()=>setCursors(c=>c.slice(0,-1))}>上一页</Button><span>第 {cursors.length} 页</span><Button disabled={!data?.nextBefore||requests.isFetching} onClick={()=>data?.nextBefore&&setCursors(c=>[...c,data.nextBefore!])}>下一页</Button></Space>
    <Modal title="申请详情" open={detailId!==undefined} onCancel={()=>setDetailId(undefined)} footer={null} destroyOnHidden>
      {!detail?<Alert type="warning" message="申请详情当前不可用，请返回列表刷新。"/>:<Descriptions column={1} size="small"><Descriptions.Item label="申请理由">{detail.reason}</Descriptions.Item><Descriptions.Item label="批准权限">{detail.grantedPermissions.map(p=>permissionLabels[p]??p).join("、")||"—"}</Descriptions.Item><Descriptions.Item label="审批人">{detail.reviewerName??"—"}</Descriptions.Item><Descriptions.Item label="审批意见">{detail.comment??"—"}</Descriptions.Item><Descriptions.Item label="撤销说明">{detail.revocationComment??"—"}</Descriptions.Item><Descriptions.Item label="批准时间">{time(detail.approvedAt)}</Descriptions.Item><Descriptions.Item label="服务器时间">{time(detail.serverTime)}</Descriptions.Item></Descriptions>}
    </Modal>
    <Modal title="申请知识库访问" open={createOpen} onCancel={close} maskClosable={!dirty&&!busy} confirmLoading={busy} okText="提交申请" okButtonProps={{disabled:!target,"aria-label":"提交申请"}} onOk={()=>form.submit()} destroyOnHidden>
      {error&&<Alert type="error" showIcon message={error}/>}
      <Form form={form} layout="vertical" preserve={false} disabled={busy} initialValues={{permissions:["READ"],durationDays:1}} onValuesChange={changed=>{setDirty(true);if("code"in changed)setTarget(undefined);}} onFinish={values=>{if(target)void mutate(()=>api("/access-requests",json("POST",values)),"访问申请已提交");}}>
        <Form.Item name="code" label="申请码" rules={[{required:true,message:"请填写知识库管理者提供的申请码"}]}><Input.Password autoComplete="off" maxLength={128}/></Form.Item>
        <Button disabled={busy} onClick={async()=>{setBusy(true);setError("");setTarget(undefined);try{const code=String(form.getFieldValue("code")??"").trim();const value=await api<Target>("/access-requests/resolve",json("POST",{code}));form.setFieldValue("code",code);setTarget(value);}catch(e){setError((e as Error).message);}finally{setBusy(false);}}}>确认知识库</Button>
        {target&&<p className="access-request-target">申请目标：{target.libraryName}</p>}
        <Form.Item name="permissions" label="需要的权限" rules={[{validator:(_,v:string[])=>v?.includes("READ")?Promise.resolve():Promise.reject(new Error("必须包含阅读权限"))}]}><Checkbox.Group options={Object.entries(permissionLabels).map(([value,label])=>({value,label,disabled:value==="READ"}))}/></Form.Item>
        <Form.Item name="durationDays" label="申请天数" rules={[{required:true}]}><InputNumber min={1} max={target?.maxDurationDays??30} precision={0}/></Form.Item>
        <Form.Item name="reason" label="申请理由" rules={[{required:true,whitespace:true,message:"请说明访问用途"},{max:500}]}><Input.TextArea rows={3} maxLength={500} showCount/></Form.Item>
      </Form>
    </Modal>
    <Modal title={decision?.action==="approve"?"审批访问申请":decision?.action==="reject"?"拒绝访问申请":"撤销限时授权"} open={!!decision} onCancel={close} maskClosable={!dirty&&!busy} confirmLoading={busy} okText="确认提交" okButtonProps={{disabled:requests.isError,"aria-label":"确认提交"}} onOk={()=>reviewForm.submit()} destroyOnHidden>
      {error&&<Alert type="error" showIcon message={error}/>}
      {requests.isError?<Alert type="warning" message="申请数据暂不可用，审批已暂停；意见草稿保留。"/>:decision&&<p>{decision.item.applicantName} · {decision.item.libraryName}<br/>{decision.item.reason}</p>}
      <Form form={reviewForm} layout="vertical" disabled={busy||requests.isError} onValuesChange={()=>setDirty(true)} onFinish={values=>decision&&void mutate(()=>api(`/access-requests/${decision.item.id}/${decision.action}`,json("POST",{version:decision.item.version,comment:values.comment,...(decision.action==="approve"?{permissions:values.permissions,durationDays:values.durationDays}:{})})),"处理结果已保存")}>
        {decision?.action==="approve"&&<><Form.Item name="permissions" label="批准权限（可缩小）" rules={[{validator:(_,v:string[])=>v?.includes("READ")?Promise.resolve():Promise.reject(new Error("必须包含阅读权限"))}]}><Checkbox.Group options={decision.item.requestedPermissions.map(value=>({value,label:permissionLabels[value]??value,disabled:value==="READ"}))}/></Form.Item><Form.Item name="durationDays" label="批准天数（从批准时起计）" rules={[{required:true}]}><InputNumber min={1} max={Math.min(30,decision.item.durationDays)} precision={0}/></Form.Item></>}
        <Form.Item name="comment" label="处理意见" rules={[{required:true,whitespace:true,message:"请填写处理意见"},{max:500}]}><Input.TextArea rows={3} maxLength={500} showCount/></Form.Item>
        <p className="muted">批准会在已有个人权限上临时增加本次能力，不改写个人授权。到期时间以服务器为准；撤销或到期后回落原有权限，其他独立的个人、部门或用户组授权仍可能使其可访问。部门与用户组授权继续遵循个人显式授权优先规则。</p>
      </Form>
    </Modal>
  </section>;
}
