"""Launch the distribution binary with only the selected dual-stack peer's IPv6 listener."""
import ipaddress,json,os,subprocess,sys
from pathlib import Path

def launch():
    mode, = sys.argv[1:]
    if mode not in ('run','check'):
        raise ValueError()
    cfg=json.loads(Path('/etc/sing-box/config.json').read_bytes())
    inbound,=[n for n in cfg['inbounds'] if n['type']=='hysteria2']
    if not inbound.get('users') or not inbound['tls']['enabled'] or cfg.get('services') or cfg.get('experimental') or cfg.get('endpoints'):
        raise ValueError()
    ip=ipaddress.IPv6Address(os.environ.pop('YUNDU_LISTEN_V6'))
    if not ip.is_global or ip.is_multicast or ip.ipv4_mapped or ip.scope_id:
        raise ValueError()
    inbound['listen']=str(ip)
    cfg['inbounds']=[inbound]
    cfg['log']={'level':'error','timestamp':False}
    # No extra node file, no process argument containing credentials.
    with os.fdopen(os.memfd_create('service-config'), 'wb') as stream:
        stream.write(json.dumps(cfg).encode())
        stream.flush()
        stream.seek(0)
        os.dup2(stream.fileno(),0,inheritable=True)
    os.execv('/usr/bin/sing-box',['/usr/bin/sing-box',mode,'-c','stdin'])
if __name__=='__main__':
    try: launch()
    except Exception:
        sys.exit('Cannot initialize the IPv6 Hysteria2 listener')
