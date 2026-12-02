import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Checkbox, Form, List, Modal, Popconfirm, Select, Space, Tag } from "antd";
import { api, json, type Library } from "../api";
import useDraftProtection from "./useDraftProtection";

type Grant={groupId:number;name:string;enabled:boolean;permissions:string[]};
type Directory={version:number;writable:boolean;grants:Grant[]};
type Candidate={id:number;name:string;type:string;enabled:boolean;version:number};
const labels:Record<string,string>={READ:"阅读",EDIT:"编辑",DOWNLOAD:"下载"};
export default function LibraryGroupGrants({library,open:controlledOpen,onClose,hideTrigger=false}:{library:Library;open?:boolean;onClose?:()=>void;hideTrigger?:boolean}) {
  const {message,modal}=App.useApp(),cache=useQueryClient();
  const [localOpen,setOpen]=useState(false),[editing,setEditing]=useState<{version:number;grant?:Grant}>(),[dirty,setDirty]=useState(false),[busy,setBusy]=useState(false),[error,setError]=useState("");
  const [search,setSearch]=useState(""),[before,setBefore]=useState<number>(),[previous,setPrevious]=useState<Candidate[]>([]),[form]=Form.useForm();
  const open=controlledOpen??localOpen;
  useDraftProtection(dirty);
  const root=`/libraries/${library.id}/group-grants`;
  const query=useQuery({queryKey:["library-group-grants",library.id],queryFn:({signal})=>api<Directory>(root,{signal}),enabled:open,retry:false,gcTime:0,refetchInterval:open?5000:false});
  const data=query.isError?undefined:query.data;
  const candidates=useQuery({queryKey:["group-grant-candidates",library.id,search,before],queryFn:({signal})=>api<{items:Candidate[];nextBefore:number|null}>(`${root}/candidates?q=${encodeURIComponent(search)}${before?`&before=${before}`:""}`,{signal}),enabled:open&&!!editing&&!editing.grant,retry:false,gcTime:0});
  const choices=candidates.isError?[]:[...new Map([...previous,...candidates.data?.items??[]].map(g=>[g.id,g])).values()];
  function close(){if(busy)return;const done=()=>{setOpen(false);onClose?.();setEditing(undefined);setDirty(false);setError("");};if(dirty)modal.confirm({title:"放弃未保存的用户组授权？",okText:"放弃修改",cancelText:"继续编辑",onOk:done});else done();}
  function begin(grant?:Grant){if(!data)return;setEditing({version:data.version,grant});setError("");setDirty(false);setSearch("");setBefore(undefined);setPrevious([]);form.setFieldsValue({groupId:grant?.groupId,permissions:grant?.permissions??["READ"]});}
  async function remove(grant:Grant){if(!data)return;setBusy(true);setError("");try{await api(`${root}/${grant.groupId}?version=${data.version}`,{method:"DELETE"});await cache.invalidateQueries();message.success("用户组授权已撤销");}catch(e){setError((e as Error).message);await query.refetch();}finally{setBusy(false);}}
  return <>{!hideTrigger&&<Button onClick={()=>setOpen(true)}>用户组授权</Button>}<Modal title={`用户组授权 · ${library.name}`} open={open} onCancel={close} footer={null} width={650} maskClosable={!dirty&&!busy} destroyOnHidden>
    <p className="muted">组内当前有效成员获得以下权限，资料白名单和来源权限继续生效。停用组会停止其授权；撤销组授权不会移除其他独立授权。</p>
    {query.isError&&<Alert showIcon type="error" message="组授权读取失败，旧记录已隐藏" action={<Button onClick={()=>void query.refetch()}>重试</Button>}/>}
    {error&&<Alert showIcon type="error" message={error}/>}
    {data&&<><List size="small" dataSource={data.grants} locale={{emptyText:"尚未向用户组授权"}} renderItem={g=><List.Item key={g.groupId}><Space direction="vertical" style={{minWidth:0}}><strong style={{overflowWrap:"anywhere"}}>{g.name}</strong><Space wrap><Tag>{g.enabled?"组已启用":"组已停用"}</Tag>{g.permissions.map(p=><Tag key={p}>{labels[p]??p}</Tag>)}{data.writable&&<><Button size="small" disabled={busy||!!editing} onClick={()=>begin(g)}>编辑</Button><Popconfirm title="撤销这个用户组的库授权？" onConfirm={()=>remove(g)}><Button size="small" danger disabled={busy||!!editing}>撤销</Button></Popconfirm></>}</Space></Space></List.Item>}/>{!data.writable&&<Alert type="info" message="当前知识库只可查看授权设置"/>}{data.writable&&!editing&&<Button type="primary" onClick={()=>begin()}>添加用户组</Button>}</>}
    {editing&&<Form form={form} layout="vertical" disabled={busy||!data?.writable} style={{marginTop:16}} onValuesChange={()=>setDirty(true)} onFinish={async values=>{setBusy(true);setError("");try{await api(root,json("PUT",{...values,version:editing.version}));setEditing(undefined);setDirty(false);await cache.invalidateQueries();message.success("用户组授权已保存");}catch(e){setError((e as Error).message);await query.refetch();}finally{setBusy(false);}}}>
      <Form.Item name="groupId" label="用户组" rules={[{required:true,message:"请选择用户组"}]}><Select aria-label="授权用户组" showSearch filterOption={false} disabled={!!editing.grant||busy||!data?.writable} onSearch={value=>{setSearch(value);setBefore(undefined);setPrevious([]);}} loading={candidates.isFetching} options={editing.grant?[{value:editing.grant.groupId,label:editing.grant.name}]:choices.filter(g=>!data?.grants.some(existing=>existing.groupId===g.id)).map(g=>({value:g.id,label:`${g.name}（${g.type==="STATIC"?"静态":"动态"}）`}))}/></Form.Item>
      {!editing.grant&&candidates.data?.nextBefore&&!candidates.isError&&<Button size="small" onClick={()=>{setPrevious(choices);setBefore(candidates.data!.nextBefore!);}}>更多用户组</Button>}
      {candidates.isError&&<Alert type="warning" message="候选组读取失败，旧候选已隐藏" action={<Button onClick={()=>void candidates.refetch()}>重试</Button>}/>}
      <Form.Item name="permissions" label="授予权限" rules={[{validator:(_,v:string[])=>v?.includes("READ")?Promise.resolve():Promise.reject(new Error("必须包含阅读权限"))}]}><Checkbox.Group options={Object.entries(labels).map(([value,label])=>({value,label,disabled:value==="READ"}))}/></Form.Item>
      <Space wrap><Button type="primary" htmlType="submit" loading={busy}>保存授权</Button><Button disabled={busy} onClick={()=>{const done=()=>{setEditing(undefined);setDirty(false);};if(dirty)modal.confirm({title:"放弃未保存的组授权修改？",okText:"放弃修改",cancelText:"继续编辑",onOk:done});else done();}}>取消编辑</Button>{error&&<Button disabled={busy||!data} onClick={()=>modal.confirm({title:"重新载入会覆盖当前授权草稿，继续？",okText:"重新载入",cancelText:"保留草稿",onOk:()=>{if(data){const current=data.grants.find(g=>g.groupId===editing.grant?.groupId);begin(current);}}})}>重新载入设置</Button>}</Space>
    </Form>}
  </Modal></>;
}
