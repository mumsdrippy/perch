import cairocffi as c, math, sys
W,H,FPS,N=1280,720,15,900
s=c.ImageSurface(c.FORMAT_RGB24,W,H)
bg=c.ImageSurface(c.FORMAT_RGB24,W,H); g=c.Context(bg)
def rect(x,y,w,h,col): g.set_source_rgb(*col); g.rectangle(x,y,w,h); g.fill()
p=c.LinearGradient(0,0,0,420)
for o,col in((0,(.36,.50,.62)),(1,(.86,.80,.70))): p.add_color_stop_rgb(o,*col)
g.set_source(p); g.rectangle(0,0,W,430); g.fill()
for x,w,h,col in((0,230,250,(.62,.60,.57)),(260,170,190,(.70,.62,.54)),(930,350,300,(.58,.60,.60)),(700,190,170,(.66,.64,.58))):
    rect(x,420-h,w,h,col)
    for i in range(int(w//58)):
        for j in range(int(h//78)): rect(x+18+i*56,420-h+22+j*74,26,38,(.30,.35,.38) if (i+j)%4 else (.95,.82,.52))
for cx,cy,r in((500,330,80),(560,300,95),(630,340,75),(880,350,60)):
    g.set_source_rgb(.27,.40,.31); g.arc(cx,cy,r,0,7); g.fill()
rect(545,350,20,90,(.32,.26,.21))
rect(0,420,W,90,(.42,.43,.44)); rect(0,418,W,5,(.60,.60,.58))
for x in range(20,W,170): rect(x,461,80,5,(.72,.72,.70))
p=c.LinearGradient(0,510,0,H); p.add_color_stop_rgb(0,.66,.62,.56); p.add_color_stop_rgb(1,.50,.46,.41)
g.set_source(p); g.rectangle(0,510,W,H-510); g.fill()
g.set_source_rgba(.35,.32,.28,.5); g.set_line_width(2)
for i in range(-8,26): g.move_to(640+(i*80-640)*.7,510); g.line_to(640+(i*80-640)*1.9,H); 
for y in(545,595,660): g.move_to(0,y); g.line_to(W,y)
g.stroke()
rect(0,470,390,95,(.78,.74,.67)); rect(0,462,390,10,(.55,.50,.44)); rect(890,470,390,95,(.78,.74,.67)); rect(890,462,390,10,(.55,.50,.44))
rect(384,380,34,190,(.70,.65,.58)); rect(862,380,34,190,(.70,.65,.58))
fg=c.ImageSurface(c.FORMAT_ARGB32,W,H); q=c.Context(fg); q.set_source_rgb(.16,.20,.20); q.set_line_width(5)
for x in range(424,640,18): q.move_to(x,412); q.line_to(x,574)
for y in(420,565): q.move_to(420,y); q.line_to(636,y)
q.stroke()
for i in range(N):
    g=c.Context(s); g.set_source_surface(bg); g.paint(); t=i/FPS
    def car(x,col):
        g.set_source_rgb(*col); g.rectangle(x,440,150,30); g.fill(); g.move_to(x+25,440); g.line_to(x+45,415); g.line_to(x+108,415); g.line_to(x+130,440); g.fill()
        g.set_source_rgb(.12,.12,.13)
        for w in(32,118): g.arc(x+w,471,13,0,7); g.fill()
    if t<9: car(-160+t*170,(.70,.24,.20))
    if 33<t<42: car(1290-(t-33)*170,(.88,.88,.86))
    def person(x,y,k,col):
        a=math.sin(t*6)*.45; g.save(); g.translate(x,y); g.scale(k,k); g.set_line_cap(c.LINE_CAP_ROUND)
        g.set_source_rgba(0,0,0,.18); g.save(); g.scale(1,.2); g.arc(0,0,34,0,7); g.fill(); g.restore()
        g.set_source_rgb(.20,.22,.30); g.set_line_width(15)
        for d in(a,-a): g.move_to(0,-70); g.line_to(math.sin(d)*62,-6)
        g.stroke(); g.set_source_rgb(*col); g.set_line_width(34); g.move_to(0,-82); g.line_to(0,-128); g.stroke()
        g.set_line_width(10)
        for d in(a,-a): g.move_to(0,-134); g.line_to(math.sin(-d)*46,-82)
        g.stroke(); g.set_source_rgb(.55,.38,.28); g.arc(0,-168,17,0,7); g.fill(); g.set_source_rgb(.12,.10,.10); g.arc(0,-173,17,math.pi,0); g.fill(); g.restore()
    if 14<t<30: person(1330-(t-14)*92,650,1.15,(.20,.45,.52))
    if 40<t<56: person(-40+(t-40)*88,508,.62,(.80,.55,.22))
    g.set_source_surface(fg); g.paint()
    s.flush(); sys.stdout.buffer.write(bytes(s.get_data()))
