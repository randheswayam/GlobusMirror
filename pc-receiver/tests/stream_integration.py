# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 TAN GLOBUS AI
"""End-to-end streaming test: a simulated phone pairs with the real receiver code and streams
real H.264 over UDP (Wi-Fi path) and TCP (USB path). Exit code 0 = all checks passed."""
import os, sys, socket, struct, threading, time, subprocess, tempfile
from pathlib import Path
os.environ["SDL_VIDEODRIVER"]="dummy"; os.environ["SDL_AUDIODRIVER"]="dummy"
_home=tempfile.mkdtemp(prefix="airmirror-test-")
os.environ["HOME"]=_home; os.environ["USERPROFILE"]=_home
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import numpy as np, av
import airmirror_receiver as R
FAILED=[]
def ok(c,m):
    print(("PASS " if c else "FAIL ")+m)
    if not c: FAILED.append(m)
CP,VP,AP=37183,37184,37185
st=R.ReceiverState("123456",VP,AP)
threading.Thread(target=R.tcp_control_loop,args=(st,CP),daemon=True).start()
threading.Thread(target=R.udp_discovery_loop,args=(st,CP),daemon=True).start()
threading.Thread(target=R.udp_video_loop,args=(st,),daemon=True).start()
time.sleep(0.5)
# 0 offline discovery, USB token & 4K preset checks
ds=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); ds.settimeout(1.0)
ds.sendto(R.DISCOVER_REQ,("127.0.0.1",CP))
dresp,_=ds.recvfrom(256); ds.close()
ok(dresp.decode().startswith(R.DISCOVER_RESP_PREFIX+"|"), f"offline UDP discovery replied: {dresp.decode()}")
utok=R.get_or_create_usb_token()
ok(len(utok)==32 and R.get_or_create_usb_token()==utok, "persistent USB auto-pair token created")
ok(R._preset_index_from_dimensions(1600,720)==0 and R._preset_index_from_dimensions(2400,1080)==1 and R._preset_index_from_dimensions(3200,1440)==2 and R._preset_index_from_dimensions(3840,1728)==3, "all 4 resolution presets (720p/1080p/1440p/2160p 20:9) classified")
def pair(code,name="Phone"):
    s=socket.create_connection(("127.0.0.1",CP)); cb=code.encode(); nb=name.encode()
    R.write_tcp_message(s,R.MSG_PAIR_REQUEST,struct.pack(">I",len(cb))+cb+struct.pack(">I",len(nb))+nb)
    t,p=R.read_tcp_message(s)
    if p[:1]==bytes([R.PAIR_OK]):
        # A successful pair is followed by the secret for the phone's USB touch server.
        tt,tp=R.read_tcp_message(s)
        ok(tt==R.MSG_SHELL_INPUT_TOKEN and tp.decode()==st.shell_token and len(tp)==32, "touch-server token sent only after a successful pair")
    return s,p
# 1 brute-force rotation
for i in range(5):
    s,p=pair("000000"); ok(p[0]==R.PAIR_INVALID_CODE, f"wrong code #{i+1} rejected") if i in (0,4) else None; s.close()
ok(st.pairing_code!="123456", f"pairing code rotated after 5 failures -> {st.pairing_code}")
# 2 pair with correct code
s,p=pair(st.pairing_code); ok(p[0]==R.PAIR_OK, "correct code paired")
tl=struct.unpack(">I",p[1:5])[0]; token=p[5:5+tl].decode()
time.sleep(0.2); ok(st.client_ip=="127.0.0.1", f"client_ip recorded = {st.client_ip}")
R.write_tcp_message(s,R.MSG_STREAM_CONFIG,struct.pack(">HHBBIBIB",1280,720,60,0,10_000_000,0,48000,2))
R.write_tcp_message(s,R.MSG_HEARTBEAT_PING,struct.pack(">q",42))
t,p=R.read_tcp_message(s); ok(t==R.MSG_HEARTBEAT_PONG, "heartbeat pong")
# probe race: phone checks USB tunnel by connect+close
for _ in range(3):
    pr=socket.create_connection(("127.0.0.1",CP)); pr.close()
time.sleep(0.5)
ok(st.connected_device is not None, f"probe connections do not disconnect the session ({st.connected_device})")
# 3 encode real H.264
try:
    av.codec.Codec("libx264","w")
except Exception:
    print("SKIP libx264 encoder not available on this machine"); sys.stdout.flush(); os._exit(0)
enc=av.CodecContext.create("libx264","w"); enc.width,enc.height,enc.pix_fmt=1280,720,"yuv420p"
enc.framerate=60; enc.options={"tune":"zerolatency","preset":"ultrafast","g":"30","bf":"0"}
frames=[]
for i in range(60):
    a=np.zeros((720,1280,3),np.uint8); a[:, (i*20)%1280:(i*20)%1280+100]=255
    for pk in enc.encode(av.VideoFrame.from_ndarray(a,format="rgb24").reformat(format="yuv420p")):
        frames.append((bytes(pk),pk.is_keyframe))
def frags(fid,data,key):
    ch=[data[i:i+1300] for i in range(0,len(data),1300)]
    return [struct.pack(R.UDP_HEADER_FMT,R.UDP_MAGIC,1,(1 if key else 0)|(2 if j==len(ch)-1 else 0),fid,j,len(ch),fid*16666)+c for j,c in enumerate(ch)]
u=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
# 4 source filter: send from non-loopback IP
other=subprocess.run(["hostname","-I"],capture_output=True,text=True).stdout.split() if sys.platform.startswith("linux") else []
if other:
    u2=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); u2.bind((other[0],0))
    for pkt in frags(1,*frames[0]): u2.sendto(pkt,(other[0],VP))
    time.sleep(0.3); ok(st.frame_queue.empty(), f"packets from foreign IP {other[0]} ignored")
else: print("SKIP foreign IP test (no second interface)")
# 5 stream; drop a fragment of frame 10
got=0; shape=None; s.settimeout(0.01); kf_req=0
for fid,(d,k) in enumerate(frames, start=100):
    pk=frags(fid,d,k)
    if fid==110: pk=pk[:-1] if len(pk)>1 else []
    for x in pk: u.sendto(x,("127.0.0.1",VP))
    time.sleep(1/60)
    while not st.frame_queue.empty():
        shape=st.frame_queue.get()[0].shape; got+=1
    try:
        t,_=R.read_tcp_message(s)
        if t==R.MSG_REQUEST_KEYFRAME: kf_req+=1
    except (socket.timeout, BlockingIOError): pass
# restart test: ids reset to 1 with keyframe
for fid,(d,k) in enumerate(frames[30:45], start=1):
    for x in frags(fid,d,k or fid==1): u.sendto(x,("127.0.0.1",VP))
    time.sleep(1/60)
time.sleep(0.5); n0=got
while not st.frame_queue.empty(): st.frame_queue.get(); got+=1
ok(got>n0, f"frames still shown after sender restart (+{got-n0})")
time.sleep(1.2)
while not st.frame_queue.empty(): shape=st.frame_queue.get()[0].shape; got+=1
ok(shape==(720,1280,3), f"decoded frames shape {shape}, frames shown {got}/60")
ok(kf_req>=1, f"keyframe requested after packet loss ({kf_req} requests, rate-limited)")
ok(st.dropped_frames>=1, f"dropped frame counted ({st.dropped_frames})")
print("stats fps",st.fps,"kbps",st.bitrate_kbps)
# USB/TCP media path
threading.Thread(target=R.tcp_media_loop,args=(st,),daemon=True).start(); time.sleep(0.4)
while not st.frame_queue.empty(): st.frame_queue.get()
m=socket.create_connection(("127.0.0.1",VP)); n=0; shp=None
for d,k in frames:
    R.write_tcp_message(m,R.STREAM_VIDEO,d); time.sleep(1/60)
    while not st.frame_queue.empty(): shp=st.frame_queue.get()[0].shape; n+=1
time.sleep(0.5)
while not st.frame_queue.empty(): shp=st.frame_queue.get()[0].shape; n+=1
ok(shp==(720,1280,3) and n>40, f"USB/TCP video decoded {n} frames {shp}")
# --- performance & latency paths ---
# clock alignment via 20-byte ping (phone monotonic clock = PC clock - 7 s)
fake_offset = 7_000_000
for _ in range(5):
    R.write_tcp_message(s,R.MSG_HEARTBEAT_PING,struct.pack(">qqI",1,R._now_us()-fake_offset,2))
    time.sleep(0.05)
time.sleep(0.2)
ok(st.clock_offset_us is not None and abs(st.clock_offset_us-fake_offset)<20_000, f"clock offset estimated {st.clock_offset_us}")
# scaled decode over USB with timestamps
st.decode_box=(640,360)
while not st.frame_queue.empty(): st.frame_queue.get()
m2=socket.create_connection(("127.0.0.1",VP)); items=[]
for d,k in frames:
    R.write_tcp_message(m2,R.STREAM_VIDEO_TS,struct.pack(">q",R._now_us()-fake_offset)+d); time.sleep(1/60)
    while not st.frame_queue.empty():
        it=st.frame_queue.get(); items.append((it[0],it[1],R._now_us()))
time.sleep(0.5)
shp=items[-1][0].shape if items else None
ok(shp==(360,640,3), f"decoder scaled to window box: {shp}, source {st.source_size}")
lat=[(t-(p+st.clock_offset_us))/1000 for _,p,t in items[-5:] if p is not None]
ok(len(lat)>0 and all(0<=x<200 for x in lat), f"timestamps carried through decode; sample latency ms {[round(x) for x in lat]}")
ok(st.decoder_kind in ("CPU","GPU") and (sys.platform=="win32" or st.decoder_kind=="CPU"), f"decoder kind reported: {st.decoder_kind}")

print(f"{len(FAILED)} failed")
sys.stdout.flush(); sys.stderr.flush()
os._exit(1 if FAILED else 0)
