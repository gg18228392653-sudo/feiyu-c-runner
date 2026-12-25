import sys
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

entries = (
    'include/linux/netfilter/xt_MARK.h',
    'include/linux/netfilter/xt_TCPMSS.h',
    'include/linux/netfilter/xt_connmark.h',
    'include/linux/netfilter/xt_dscp.h',
    'include/linux/netfilter/xt_rateest.h',
    'include/linux/netfilter_ipv4/ipt_ECN.h',
    'include/linux/netfilter_ipv4/ipt_TTL.h',
    'include/linux/netfilter_ipv6/ip6t_hl.h',
)
source, output = map(Path, sys.argv[1:])
with ZipFile(source) as apk, ZipFile(output, 'w') as archive:
    for name in entries:
        archive.writestr(ZipInfo(name), apk.read('assets/tcc/' + name), compress_type=ZIP_DEFLATED)
with ZipFile(source) as apk, ZipFile(output) as archive:
    assert tuple(archive.namelist()) == entries
    assert all(archive.read(name) == apk.read('assets/tcc/' + name) for name in entries)
    assert archive.testzip() is None
print(f'{len(entries)} case-sensitive header paths verified')
