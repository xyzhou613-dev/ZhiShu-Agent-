"""M-08 read-only SSH inventory. Credentials stay in ignored configuration or environment, never in reports."""
from __future__ import annotations
import argparse, base64, hashlib, json, os, re, shlex, socket, sys, urllib.request
from pathlib import Path
from uuid import uuid4

REMOTE = r'''
import csv,datetime,hashlib,io,json,pathlib,subprocess
def run(args):
    p=subprocess.run(args,capture_output=True,text=True,timeout=30)
    if p.returncode: raise RuntimeError('INVENTORY_COMMAND_FAILED')
    return p.stdout
gpus=[]
for row in csv.reader(io.StringIO(run(['nvidia-smi','--query-gpu=uuid,index','--format=csv,noheader,nounits']))):
    gpus.append(dict(uuid=row[0].strip(),index=int(row[1])))
prefix=['docker']
try: ids=run(prefix+['ps','-aq','--no-trunc']).split()
except RuntimeError:
    prefix=['sudo','-n','docker'];ids=run(prefix+['ps','-aq','--no-trunc']).split()
containers=[]
if ids:
    for c in json.loads(run(prefix+['inspect']+ids)):
        hc=c.get('HostConfig') or {}; env=c.get('Config',{}).get('Env') or []
        visible=next((v.split('=',1)[1] for v in env if v.startswith('NVIDIA_VISIBLE_DEVICES=')),None)
        containers.append(dict(key=c['Id'],name=c.get('Name','').lstrip('/'),state=c.get('State',{}).get('Status','unknown'),
            deviceRequests=[dict(ids=r.get('DeviceIDs'),count=r.get('Count'),driver=r.get('Driver'),capabilities=r.get('Capabilities')) for r in (hc.get('DeviceRequests') or [])],
            nvidiaRuntime=hc.get('Runtime')=='nvidia',visibleDevices=visible if hc.get('Runtime')=='nvidia' else None,
            manualNvidiaDevices=any('nvidia' in str(d.get('PathOnHost','')).lower() for d in (hc.get('Devices') or []))))
machine=pathlib.Path('/etc/machine-id').read_bytes().strip()
print(json.dumps(dict(nodeKey='linux-'+hashlib.sha256(machine).hexdigest(),observedAt=datetime.datetime.now(datetime.timezone.utc).isoformat(),gpus=gpus,containers=containers)))
'''

def load_config(path: Path) -> dict[str,str]:
    return dict(line.split('=',1) for line in path.read_text(encoding='utf-8-sig').splitlines() if '=' in line and not line.lstrip().startswith('#'))

def normalize(raw: dict, report_key: str | None = None) -> dict:
    gpus=[dict(uuid=g['uuid'],index=int(g['index'])) for g in raw['gpus']]
    if not gpus or len({g['uuid'] for g in gpus})!=len(gpus) or len({g['index'] for g in gpus})!=len(gpus): raise ValueError('GPU inventory missing or ambiguous')
    by_index={str(g['index']):g['uuid'] for g in gpus}; known={g['uuid'] for g in gpus}
    if any(not re.fullmatch(r'[A-Za-z0-9_.:-]{1,80}',g['uuid']) or g['index']<0 for g in gpus): raise ValueError('Invalid GPU identity')
    states={'running':'RUNNING','exited':'EXITED','created':'CREATED','paused':'PAUSED','restarting':'RESTARTING'}
    instances=[]
    for c in raw['containers']:
        if not re.fullmatch(r'[a-f0-9]{64}',c['key']): raise ValueError('Full Docker identifier required')
        cards=set(); complete=not c.get('manualNvidiaDevices',False)
        def resolve(values):
            nonlocal complete
            for value in values:
                value=str(value).strip()
                if value in ['none','void','']: continue
                if value=='all': cards.update(known)
                elif value in known: cards.add(value)
                elif value in by_index: cards.add(by_index[value])
                else: complete=False
        gpu_requests=[r for r in c.get('deviceRequests',[]) if r.get('driver')=='nvidia' or any('gpu' in cap for cap in (r.get('capabilities') or []))]
        for request in gpu_requests:
            if request.get('ids'): resolve(request['ids'])
            elif request.get('count')==-1: cards.update(known)
            else: complete=False  # A count without concrete identities does not identify selected cards.
        if not gpu_requests and c.get('nvidiaRuntime'):
            visible=c.get('visibleDevices')
            if visible is None: complete=False
            else: resolve(visible.split(','))
        instances.append(dict(key=c['key'],name=c['name'],state=states.get(c['state'],'UNKNOWN'),gpuUuids=sorted(cards),gpuIdentityComplete=complete))
    return dict(nodeKey=raw['nodeKey'],runtime='DOCKER',sourceKind='REAL',source='SSH_DOCKER_IDENTITY_V1',reportKey=report_key or str(uuid4()),observedAt=raw['observedAt'],gpus=gpus,instances=instances)

def collect(config: dict[str,str]) -> dict:
    import paramiko
    host=config['A800_SSH_HOST'].strip(); port=int(config.get('A800_SSH_PORT','22'))
    transport=paramiko.Transport(socket.create_connection((host,port),timeout=10))
    try:
        transport.start_client(timeout=10)
        fingerprint='SHA256:'+base64.b64encode(hashlib.sha256(transport.get_remote_server_key().asbytes()).digest()).decode().rstrip('=')
        if fingerprint!=config['A800_SSH_HOST_KEY_SHA256'].strip(): raise ValueError('SSH fingerprint mismatch; credentials not sent')
        if config.get('A800_SSH_KEY_FILE'):
            key=paramiko.PKey.from_path(config['A800_SSH_KEY_FILE'].strip())
            transport.auth_publickey(config['A800_SSH_USERNAME'].strip(),key)
        else: transport.auth_password(config['A800_SSH_USERNAME'].strip(),config['A800_SSH_PASSWORD'])
        channel=transport.open_session(timeout=10); channel.settimeout(75)
        channel.exec_command('python3 -c '+shlex.quote(REMOTE))
        data=channel.makefile('rb').read(4*1024*1024+1); error=channel.makefile_stderr('rb').read(65536)
        if channel.recv_exit_status()!=0 or len(data)>4*1024*1024: raise RuntimeError('Remote inventory failed; raw output suppressed')
        return normalize(json.loads(data))
    finally: transport.close()

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self,*args,**kwargs): return None

def post_report(api_url: str, token: str, report: dict) -> dict:
    from urllib.parse import urlsplit
    address=urlsplit(api_url)
    if address.username or address.password or address.query or address.fragment or address.scheme not in ['http','https']: raise ValueError('Invalid API URL')
    if address.scheme=='http' and address.hostname not in ['127.0.0.1','localhost','::1']: raise ValueError('Remote API requires HTTPS')
    request=urllib.request.Request(api_url.rstrip('/')+'/api/compute/runtime-identities/reports',data=json.dumps(report).encode(),headers={'Authorization':'Bearer '+token,'Content-Type':'application/json'})
    with urllib.request.build_opener(NoRedirect).open(request,timeout=30) as response: result=json.load(response)
    if result.get('code')!=0: raise RuntimeError('Runtime registry rejected report; inspect the authenticated management interface')
    return result['data']

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--config',type=Path,default=Path('bemodel-server/.env.properties'))
    parser.add_argument('--output',type=Path,default=Path('.local/runtime-identities.json'))
    parser.add_argument('--api-url',help='Optional target; Bearer token is read from COMPUTE_RUNTIME_API_TOKEN environment only')
    args=parser.parse_args(); report=collect(load_config(args.config))
    args.output.parent.mkdir(parents=True,exist_ok=True); args.output.write_text(json.dumps(report,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    summary=dict(instances=len(report['instances']),gpus=len(report['gpus']),unresolvedGpuIdentities=sum(not c['gpuIdentityComplete'] for c in report['instances']))
    if args.api_url:
        result=post_report(args.api_url,os.environ['COMPUTE_RUNTIME_API_TOKEN'],report);summary['reportId']=result['reportId']
    print(json.dumps(summary))

if __name__=='__main__':
    try: main()
    except Exception as error:
        print('Runtime inventory failed: '+type(error).__name__+'; credentials and raw server output were not printed',file=sys.stderr);sys.exit(1)
