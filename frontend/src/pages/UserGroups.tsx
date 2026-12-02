import { useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, App, Button, Form, Input, List, Modal, Select, Space, Switch, Table, Tag } from "antd";
import { api, json } from "../api";
import useDraftProtection from "../components/useDraftProtection";
import "./UserGroups.css";

export interface UserGroup { id:number;name:string;type:"STATIC"|"DYNAMIC";operator:"AND"|"OR";enabled:boolean;version:number;memberIds:number[];departmentIds:number[];accountIds:number[] }
type Account={id:number;username:string;displayName:string;departmentId:number|null};
type Department={id:number;code:string;name:string};
type Preview={total:number;items:Account[];nextAfter:number|null};
export default function UserGroups({onDirtyChange}:{onDirtyChange?:(dirty:boolean)=>void}={}) {
  const {message,modal}=App.useApp(),cache=useQueryClient();
  const [q,setQ]=useState(""),[cursors,setCursors]=useState<(number|undefined)[]>([undefined]);
  const [editor,setEditor]=useState<UserGroup|"new">(),[dirty,setDirty]=useState(false),[busy,setBusy]=useState(false),[error,setError]=useState("");
  const [accountSearch,setAccountSearch]=useState(""),[departmentSearch,setDepartmentSearch]=useState("");
  const [accountsBefore,setAccountsBefore]=useState<number>(),[accountOptions,setAccountOptions]=useState<Account[]>([]);
  const [preview,setPreview]=useState<Preview>(),[previewBusy,setPreviewBusy]=useState(false);
  const sequence=useRef(0),[form]=Form.useForm();
  const groupType=Form.useWatch("type",form);
  useDraftProtection(dirty,onDirtyChange);
  const groups=useQuery({queryKey:["user-groups",q,cursors.at(-1)],queryFn:({signal})=>api<{items:UserGroup[];nextBefore:number|null}>(`/admin/user-groups?q=${encodeURIComponent(q)}${cursors.at(-1)?`&before=${cursors.at(-1)}`:""}`,{signal}),retry:false,gcTime:0,refetchInterval:5000});
  const data=groups.isError?undefined:groups.data;
  const candidates=useQuery({queryKey:["group-user-candidates",accountSearch,accountsBefore],queryFn:async({signal})=>{const result=await api<{items:Account[];nextBefore:number|null}>(`/admin/user-groups/user-candidates?q=${encodeURIComponent(accountSearch)}${accountsBefore?`&before=${accountsBefore}`:""}`,{signal});return result;},enabled:!!editor,retry:false,gcTime:0});
  const departments=useQuery({queryKey:["group-department-candidates",departmentSearch],queryFn:({signal})=>api<Department[]>(`/admin/user-groups/department-candidates?q=${encodeURIComponent(departmentSearch)}`,{signal}),enabled:!!editor&&groupType==="DYNAMIC",retry:false,gcTime:0});
  const accounts=candidates.isError?[]:[...new Map([...accountOptions,...candidates.data?.items??[]].map(a=>[a.id,a])).values()];
  function begin(group:UserGroup|"new"){setEditor(group);setDirty(false);setError("");setPreview(undefined);setPreviewBusy(false);sequence.current++;setAccountOptions([]);setAccountsBefore(undefined);setAccountSearch("");setDepartmentSearch("");form.setFieldsValue(group==="new"?{name:"",type:"STATIC",operator:"OR",enabled:true,memberIds:[],departmentIds:[],accountIds:[]}:group);}
  function close(){if(busy)return;const done=()=>{setEditor(undefined);setDirty(false);sequence.current++;setPreview(undefined);setPreviewBusy(false);};if(dirty)modal.confirm({title:"放弃未保存的用户组修改？",okText:"放弃修改",cancelText:"继续编辑",onOk:done});else done();}
  function body(){const values=form.getFieldsValue();return {name:values.name,type:values.type,enabled:values.enabled,operator:values.type==="STATIC"?"OR":values.operator,memberIds:values.type==="STATIC"?values.memberIds??[]:[],departmentIds:values.type==="DYNAMIC"?values.departmentIds??[]:[],accountIds:values.type==="DYNAMIC"?values.accountIds??[]:[]};}
  async function showPreview(after?:number){const run=++sequence.current;setPreviewBusy(true);setError("");if(!after)setPreview(undefined);try{await form.validateFields();const result=await api<Preview>(`/admin/user-groups/preview${after?`?after=${after}`:""}`,json("POST",body()));if(run===sequence.current)setPreview(old=>after&&old?{...result,items:[...old.items,...result.items]}:result);}catch(e){if(run===sequence.current){setPreview(undefined);setError(e instanceof Error?e.message:"请先填写完整规则");}}finally{if(run===sequence.current)setPreviewBusy(false);}}
  const selectedIds:number[]=groupType==="DYNAMIC"?form.getFieldValue("accountIds")??[]:form.getFieldValue("memberIds")??[];
  const accountChoices=[...accounts.map(a=>({value:a.id,label:`${a.displayName} / ${a.username}`})),...selectedIds.filter(id=>!accounts.some(a=>a.id===id)).map(id=>({value:id,label:`已选择账号 #${id}`}))];
  return <section className="user-groups-page"><div className="user-groups-heading"><p className="muted">统一维护成员集合，再由知识库管理者授予访问权限。停用组会停止其授权，保留审计记录。</p><Button type="primary" onClick={()=>begin("new")}>创建用户组</Button></div>
    <Input.Search aria-label="搜索用户组" placeholder="搜索用户组名称" maxLength={100} allowClear onSearch={value=>{setQ(value.trim());setCursors([undefined]);}} style={{maxWidth:360,marginBottom:16}}/>
    {groups.isError&&<Alert type="error" showIcon message="用户组读取失败，旧数据已隐藏" action={<Button onClick={()=>void groups.refetch()}>重试</Button>}/>}
    <Table<UserGroup> rowKey="id" loading={groups.isFetching} dataSource={data?.items??[]} pagination={false} scroll={{x:650}} columns={[
      {title:"用户组",dataIndex:"name"},{title:"成员来源",render:(_,g)=>g.type==="STATIC"?`静态 · ${g.memberIds.length} 名账号`:`动态 · ${g.departmentIds.length} 个部门 / ${g.accountIds.length} 名账号`},
      {title:"状态",render:(_,g)=><Tag>{g.enabled?"启用":"停用"}</Tag>},{title:"操作",render:(_,g)=><Button size="small" onClick={()=>begin(g)}>编辑与预览</Button>},
    ]}/><Space className="user-groups-pagination"><Button disabled={cursors.length===1||groups.isFetching} onClick={()=>setCursors(c=>c.slice(0,-1))}>上一页</Button><span>第 {cursors.length} 页</span><Button disabled={!data?.nextBefore||groups.isFetching} onClick={()=>data?.nextBefore&&setCursors(c=>[...c,data.nextBefore!])}>下一页</Button></Space>
    <Modal title={editor==="new"?"创建用户组":"编辑用户组"} open={!!editor} onCancel={close} maskClosable={!dirty&&!busy} width={680} okText="保存用户组" confirmLoading={busy} okButtonProps={{disabled:groups.isError||previewBusy,"aria-label":"保存用户组"}} onOk={()=>form.submit()} destroyOnHidden>
      {error&&<Alert type="error" showIcon message={error}/>}
      {error&&editor&&editor!=="new"&&<Button disabled={busy} onClick={()=>modal.confirm({title:"重新载入会覆盖当前用户组草稿，继续？",okText:"重新载入",cancelText:"保留草稿",onOk:async()=>{setBusy(true);try{begin(await api<UserGroup>(`/admin/user-groups/${editor.id}`));}catch(e){setError((e as Error).message);}finally{setBusy(false);}}})}>重新载入已保存版本</Button>}
      {groups.isError&&<Alert type="warning" showIcon message="权限目录暂不可用，修改草稿保留，保存已暂停。"/>}
      <Form form={form} layout="vertical" disabled={busy||groups.isError} onValuesChange={()=>{setDirty(true);sequence.current++;setPreview(undefined);setPreviewBusy(false);}} onFinish={async()=>{if(!editor)return;setBusy(true);setError("");try{await api(editor==="new"?"/admin/user-groups":`/admin/user-groups/${editor.id}`,json(editor==="new"?"POST":"PUT",{...body(),...(editor==="new"?{}:{version:editor.version})}));setDirty(false);setEditor(undefined);await cache.invalidateQueries();message.success("用户组已保存");}catch(e){setError((e as Error).message);}finally{setBusy(false);}}}>
        <Form.Item name="name" label="用户组名称" rules={[{required:true,whitespace:true,message:"请填写名称"},{max:100}]}><Input maxLength={100}/></Form.Item>
        <Space wrap><Form.Item name="type" label="组类型"><Select aria-label="用户组类型" style={{width:180}} options={[{value:"STATIC",label:"静态成员"},{value:"DYNAMIC",label:"动态规则"}]}/></Form.Item><Form.Item name="enabled" label="启用状态" valuePropName="checked"><Switch checkedChildren="启用" unCheckedChildren="停用"/></Form.Item></Space>
        {groupType==="DYNAMIC"&&<><Form.Item name="operator" label="部门与账号规则的关系"><Select aria-label="规则关系" options={[{value:"OR",label:"满足任一维度（或）"},{value:"AND",label:"同时满足两个维度（且）"}]}/></Form.Item><Form.Item name="departmentIds" label="所属部门（最多20个，部门内任一）"><Select mode="multiple" maxCount={20} showSearch filterOption={false} aria-label="动态组部门" onSearch={setDepartmentSearch} loading={departments.isFetching} options={departments.isError?[]:[...(departments.data??[]).map(d=>({value:d.id,label:`${d.name} / ${d.code}`})),...(form.getFieldValue("departmentIds")??[]).filter((id:number)=>!departments.data?.some(d=>d.id===id)).map((id:number)=>({value:id,label:`已选择部门 #${id}`}))]}/></Form.Item></>}
        <Form.Item name={groupType==="DYNAMIC"?"accountIds":"memberIds"} label={groupType==="DYNAMIC"?"明确账号（最多100名，账号内任一）":"静态成员（最多500名，可先建空组）"} rules={[{validator:(_,v:number[])=>groupType==="STATIC"?Promise.resolve():((v?.length||form.getFieldValue("departmentIds")?.length)?Promise.resolve():Promise.reject(new Error("动态组至少选择部门或账号中的一项")))}]}><Select mode="multiple" maxCount={groupType==="DYNAMIC"?100:500} showSearch filterOption={false} aria-label="用户组账号" loading={candidates.isFetching} onSearch={value=>{setAccountSearch(value);setAccountsBefore(undefined);setAccountOptions([]);}} options={accountChoices}/></Form.Item>
        {(candidates.isError||departments.isError)&&<Alert type="warning" message="候选目录读取失败，旧候选已隐藏" action={<Button onClick={()=>{void candidates.refetch();void departments.refetch();}}>重试目录</Button>}/>}
        {candidates.data?.nextBefore&&!candidates.isError&&<Button size="small" onClick={()=>{setAccountOptions(accounts);setAccountsBefore(candidates.data!.nextBefore!);}}>更多候选账号</Button>}
        <p className="muted">动态规则仅按直属部门匹配；同一列表内满足任一项。只有一个非空维度时直接匹配该维度。账号停用或需修改密码时不进入有效成员集合。</p>
      </Form>
      <Button onClick={()=>void showPreview()} disabled={busy||groups.isError} loading={previewBusy}>预览规则命中成员</Button>
      {preview&&!groups.isError&&<div className="group-preview"><p>规则命中 {preview.total} 名成员；预览不保存修改，启用组并完成知识库授权后才生效。</p><List size="small" dataSource={preview.items} renderItem={a=><List.Item key={a.id}>{a.displayName} / {a.username}</List.Item>}/>{preview.nextAfter&&<Button loading={previewBusy} onClick={()=>void showPreview(preview.nextAfter!)}>继续查看成员</Button>}</div>}
    </Modal>
  </section>;
}
