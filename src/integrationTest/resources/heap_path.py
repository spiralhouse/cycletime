# Diagnosis only: the shortest way from a root of the garbage collector to byte[LENGTH] in a heap dump,
# not following Reference.referent (a weak reference keeps nothing). usage: heap_path.py DUMP LENGTH
import collections, struct, sys
f = open(sys.argv[1], 'rb').read()
wanted = int(sys.argv[2])
p = f.index(b'\0') + 1
assert struct.unpack_from('>I', f, p)[0] == 8
p += 12
u4 = lambda o: struct.unpack_from('>I', f, o)[0]
u8 = lambda o: struct.unpack_from('>Q', f, o)[0]
u2 = lambda o: struct.unpack_from('>H', f, o)[0]
size = {2: 8, 4: 1, 5: 2, 6: 4, 7: 8, 8: 1, 9: 2, 10: 4, 11: 8}
strings, classname, serialclass, classes, instances, objarrays, found, roots = {}, {}, {}, {}, {}, {}, [], {}
frames, traces, threads, framerefs = {}, {}, {}, collections.defaultdict(list)
while p < len(f):
    tag, length = f[p], u4(p + 5); body = p + 9; p = body + length
    if tag == 1: strings[u8(body)] = f[body + 8:body + length].decode('utf8', 'replace')
    elif tag == 2: classname[u8(body + 4)] = u8(body + 16); serialclass[u4(body)] = u8(body + 4)
    elif tag == 4: frames[u8(body)] = (u8(body + 8), u8(body + 24), u4(body + 32), struct.unpack_from('>i', f, body + 36)[0])
    elif tag == 5: traces[u4(body)] = [u8(body + 12 + 8 * i) for i in range(u4(body + 8))]
    elif tag in (0x0c, 0x1c):
        q = body
        while q < p:
            sub = f[q]; q += 1
            if sub == 0xff: roots.setdefault(u8(q), 'unknown'); q += 8
            elif sub == 0x01: roots.setdefault(u8(q), 'JNI global'); q += 16
            elif sub == 0x02: framerefs[u8(q)].append((u4(q + 8), u4(q + 12))); roots.setdefault(u8(q), 'JNI local'); q += 16
            elif sub == 0x03: framerefs[u8(q)].append((u4(q + 8), u4(q + 12))); roots.setdefault(u8(q), 'Java frame'); q += 16
            elif sub == 0x04: roots.setdefault(u8(q), 'native stack'); q += 12
            elif sub == 0x05: roots.setdefault(u8(q), 'sticky class'); q += 8
            elif sub == 0x06: roots.setdefault(u8(q), 'thread block'); q += 12
            elif sub == 0x07: roots.setdefault(u8(q), 'monitor'); q += 8
            elif sub == 0x08: roots.setdefault(u8(q), 'thread object'); threads[u4(q + 8)] = (u8(q), u4(q + 12)); q += 16
            elif sub == 0x20:
                cid = u8(q); sup = u8(q + 12); q += 8 + 4 + 8 * 6 + 4
                n = u2(q); q += 2
                for _ in range(n): t = f[q + 2]; q += 3 + size[t]
                n = u2(q); q += 2; statics = []
                for _ in range(n):
                    name = u8(q); t = f[q + 8]; q += 9
                    if t == 2: statics.append((name, u8(q)))
                    q += size[t]
                n = u2(q); q += 2; fields = []
                for _ in range(n): fields.append((u8(q), f[q + 8])); q += 9
                classes[cid] = (sup, statics, fields)
            elif sub == 0x21:
                oid, cid, n = u8(q), u8(q + 12), u4(q + 20); instances[oid] = (cid, q + 24); q += 24 + n
            elif sub == 0x22:
                oid, n, cid = u8(q), u4(q + 12), u8(q + 16); objarrays[oid] = (cid, q + 24, n); q += 24 + 8 * n
            elif sub == 0x23:
                oid, n, t = u8(q), u4(q + 12), f[q + 16]
                if n == wanted and t == 8: found.append(oid)
                q += 17 + n * size[t]
            else: raise Exception('subtag %x' % sub)
name = lambda cid: strings.get(classname.get(cid), '?')
def children(o):
    if o in instances:
        cid, at = instances[o]; c = cid
        while c in classes:
            sup, _, fields = classes[c]
            for n, t in fields:
                if t == 2 and not (strings[n] == 'referent' and name(c) == 'java/lang/ref/Reference'): yield strings[n], u8(at)
                at += size[t]
            c = sup
    elif o in objarrays:
        _, at, n = objarrays[o]
        for i in range(n): yield '[%d]' % i, u8(at + 8 * i)
    elif o in classes:
        for n, v in classes[o][1]: yield 'static ' + strings[n], v
def label(o):
    if o in instances: return name(instances[o][0])
    if o in objarrays: return name(objarrays[o][0])
    if o in classes: return 'class ' + name(o)
    return 'byte[%d]' % wanted if o in found else 'array'
def field(o, wanted_name):
    return next((child for n, child in children(o) if n == wanted_name), None)
def thread_name(oid):
    value = field(field(oid, 'name') or 0, 'value')
    if not value: return '?'
    at = f.find(struct.pack('>BQ', 0x23, value))
    return f[at + 18:at + 18 + u4(at + 13)].decode('latin1') if at >= 0 else '?'
def where(o):
    for serial, number in framerefs.get(o, []):
        oid, trace = threads.get(serial, (0, 0))
        stack = traces.get(trace, [])
        print('  held by frame %d of thread "%s"' % (number, thread_name(oid)))
        for i, frame in enumerate(stack[:40]):
            method, source, klass, line = frames[frame]
            print('    %s#%d %s.%s (%s:%d)' % ('>' if i == number else ' ', i, strings.get(classname.get(serialclass.get(klass)), '?'), strings.get(method), strings.get(source), line))
parent = {r: None for r in roots}
queue = collections.deque(roots)
while queue:
    o = queue.popleft()
    for via, child in children(o):
        if child and child not in parent: parent[child] = (o, via); queue.append(child)
print('byte[%d] in the dump: %d, strongly reachable: %d' % (wanted, len(found), sum(1 for b in found if b in parent)))
for b in found:
    if b not in parent: continue
    path = []; o = b
    while parent[o]: path.append('  .%s -> %s' % (parent[o][1], label(o))); o = parent[o][0]
    print('root (%s) %s' % (roots[o], label(o))); print('\n'.join(reversed(path)))
    where(o)
