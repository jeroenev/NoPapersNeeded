#!/usr/bin/env python3
"""bench.py <out.jsonl> <reps> [scenario,...] [--detekt]: incremental build timings, round robin.
Every edit is unique and stacks on the last one, so no task is ever up to date or cached by luck."""
import json,os,re,subprocess,sys,time,glob
C='core/src/commonMain/kotlin/dev/npn/core/'
def find(rel):  # a file keeps its package path when a module takes it
    hit=glob.glob(f'*/src/*/kotlin/dev/npn/core/{rel}')+glob.glob(f'*/*/src/*/kotlin/dev/npn/core/{rel}')
    assert len(hit)==1,(rel,hit); return hit[0]
# scenario: file, body (anchor, replacement), signature (anchor, replacement), test class
S={
 'mail':('mail/MailAccount.kt',("val stem = fileName.substringBeforeLast('.', fileName).trim()","{a}\n    require({n} > 0) {{ \"bench\" }}"),("fun imageAttachmentPdfName(fileName: String","{a}, bench{n}: Int = 0"),'dev.npn.core.mail.MailAccountTest'),
 'db':('db/FtsQuery.kt',('val tokens = query.trim()','require({n} > 0) {{ "bench" }}\n        {a}'),("fun sanitize(query: String","{a}, bench{n}: Int = 0"),'dev.npn.core.db.FtsQueryTest'),
 'index':('index/WriteSettle.kt',('val age = now - meta.mtimeMillis','{a}\n        require({n} > 0) {{ "bench" }}'),("suspend fun verdict(meta: FileMeta","{a}, bench{n}: Int = 0"),'dev.npn.core.index.IndexerWriteSettleTest'),
 'app':('app/Filters.kt',('get() = this == LibraryFilter()','get() = {n} > 0 && this == LibraryFilter()'),("fun withFieldEquals(\n        key: String,\n        value: String?,","{a}\n        bench{n}: Int = 0,"),'dev.npn.core.app.LibraryFilterEditsTest'),
 'util':('util/Errors.kt',('"Unknown error"','"Unknown error {n}"'),("fun Throwable.reason(","{a}bench{n}: Int = 0"),'dev.npn.core.util.ErrorsTest'),
 'test':('mail/MailAccountTest.kt',('private fun account(','private fun bench{n}() = {n}\n\n    {a}'),None,'dev.npn.core.mail.MailAccountTest'),
}
orig={}
def edit(key,kind,n):
    f,body,sig,_=S[key]; p=find(f)
    if p not in orig: orig[p]=open(p).read(); state[p]={}
    state[p][kind]=n   # the last edit of each kind stays, so one build changes one thing
    t=orig[p]
    for k,ed in(('body',body),('sig',sig)):
        if k in state[p]:
            assert t.count(ed[0])==1,(p,ed[0]); t=t.replace(ed[0],ed[1].format(a=ed[0],n=state[p][k]))
    open(p,'w').write(t)
state={}
def cpu():
    v=list(map(int,open('/proc/stat').readline().split()[1:])); return sum(v),v[3]+v[4]
def run(tasks):
    for f in glob.glob('build/reports/profile/*.html'): os.remove(f)
    out=subprocess.run(['./gradlew','--no-build-cache','--profile','--console=plain',*os.environ.get('BENCH_ARGS','').split(),*tasks],capture_output=True,text=True)
    txt=out.stdout+out.stderr
    if out.returncode: print(txt[-4000:]); raise SystemExit('build failed: see above')
    h=open(glob.glob('build/reports/profile/*.html')[0]).read()
    def sec(s):
        m=re.findall(r'([\d.]+)(h|m|s)',s); return sum(float(x)*{'h':3600,'m':60,'s':1}[u] for x,u in m)
    total=sec(re.search(r'Total Build Time</td>\s*<td class="numeric">([^<]+)',h).group(1))
    tk={}
    for m in re.finditer(r'<td class="indentPath">([^<]+)</td>\s*<td class="numeric">([^<]+)</td>\s*<td>([^<]*)</td>',h):
        if 'UP-TO-DATE' not in m.group(3) and 'NO-SOURCE' not in m.group(3) and sec(m.group(2))>=.05: tk[m.group(1)]=round(sec(m.group(2)),2)
    return total,tk,'waiting for a Gradle build slot' in txt
def tasks_for(test):  # the test's module, so the same script measures before and after a split
    rel=test.replace('dev.npn.core.','').replace('.','/')+'.kt'; return ':'+find(rel).split('/src/')[0].replace('/',':')+':desktopTest'
if __name__=='__main__':
    out,reps=sys.argv[1],int(sys.argv[2]); detekt='--detekt' in sys.argv
    keys=sys.argv[3].split(',') if len(sys.argv)>3 and sys.argv[3][0]!='-' else list(S)
    n=int(time.time())%1000000
    def tasks(k): return [tasks_for(S[k][3]),'--tests',S[k][3]]
    ui=[':composeApp:desktopTest','--tests','dev.npn.app.GridSizingMathTest']
    try:
        for k in keys: run(tasks(k))
        run(ui)
        if detekt: run(['detektTyped'])
        for rep in range(-1,reps):       # rep -1 warms up and is dropped
            for k in keys:
                for kind in('body','sig'):
                    if S[k][2] is None and kind=='sig': continue
                    if detekt and kind=='sig': continue
                    n+=1; edit(k,kind,n)
                    for name,t in((('detekt',['detektTyped']),) if detekt else (('test',tasks(k)),('ui',ui))):
                        l0=os.getloadavg()[0]; c0=cpu(); total,tk,w=run(t); c1=cpu()
                        r=dict(rep=rep,pkg=k,kind=kind,what=name,total=total,tasks=tk,load=l0,busy=round(1-(c1[1]-c0[1])/(c1[0]-c0[0]),2),waited=w,at=time.strftime('%H:%M:%S'))
                        open(out,'a').write(json.dumps(r)+'\n'); print(rep,k,kind,name,total,r['busy'],flush=True)
    finally:
        for p,t in orig.items(): open(p,'w').write(t)
