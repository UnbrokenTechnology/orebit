# uv run --no-project --with matplotlib python draw.py VISIT_DIR   (visit-*.tsv from FloodCensus.log: x y z edits g move)
import sys, os, matplotlib; matplotlib.use('Agg')
import matplotlib.pyplot as plt
from matplotlib.patches import Rectangle
V=sys.argv[1]; O=os.path.dirname(os.path.abspath(__file__))
INK,SOFT,BLUE,ORANGE,RED,MUTE='#141414','#5a5a5a','#2a6fb5','#d06a00','#a3155c','#bdbab6'
plt.rcParams.update({'font.family':'Avenir Next Condensed','font.size':13,'text.color':INK})
W=348/72
def save(f,n): f.savefig(f'{O}/{n}.png',dpi=220,facecolor='white'); plt.close(f)

# ---- the world: from above and cut through the middle
f=plt.figure(figsize=(W,6.6))
a=f.add_axes([.13,.60,.74,.355]); a.set_aspect('equal'); a.set_xlim(-66,82); a.set_ylim(-66,82); a.axis('off')
a.add_patch(Rectangle((-64,-64),144,144,fc=MUTE,ec=INK,lw=1.2))
for k in range(-64,81,16): a.plot([k,k],[-64,80],color='white',lw=.7); a.plot([-64,80],[k,k],color='white',lw=.7)
a.plot(8,8,'o',ms=11,color=BLUE,mec='white',mew=2); a.text(8,-8,'start, and the goal straight above it',va='center',ha='center',weight='bold',fontsize=12.5,bbox=dict(fc='white',ec='none',pad=2))
a.set_title('From above: 144 × 144 stone, flat, empty',fontsize=13,weight='bold',pad=5)
b=f.add_axes([.13,.03,.74,.50]); b.set_aspect('equal'); b.set_xlim(-66,82); b.set_ylim(-6,108); b.axis('off')
b.add_patch(Rectangle((-64,1),144,63,fc='#e8f0f8',ec='none')); b.add_patch(Rectangle((-64,-2.5),144,3.5,fc=INK,ec='none'))
b.plot([-64,80],[64,64],color=INK,lw=1.4,ls=(0,(5,3)))
b.text(-63,66,'the loaded world\nends here, at 64',va='bottom'); b.text(-62,32,'only air:\nnothing to climb,\nnothing to stand on',va='center',color=SOFT)
b.plot([8,8],[4,97],color=ORANGE,lw=2,ls=(0,(2,2))); b.plot(8,2.5,'o',ms=11,color=BLUE,mec='white',mew=2); b.text(14,4,'start',va='bottom',weight='bold')
b.plot(8,100,'*',ms=17,color=RED,mec='white',mew=1); b.text(16,100,'goal, 100 up',va='center',weight='bold')
b.set_title('Cut from the side',fontsize=13,weight='bold',pad=3)
save(f,'world')

# ---- the four visited sets, same view
def pts(n):
    U={}
    for l in open(f'{V}/visit-FLOOD-{n}.tsv'):
        r=l.split('\t'); U[tuple(map(int,r[:3]))]=1
    return list(U)
def panel(ax,n,title,sub,c):
    P=pts(n); G=[p for p in P if p[1]==0]; T=sorted((p for p in P if p[1]>0),key=lambda p:-(p[2]))
    ax.computed_zorder=False
    ax.plot([-64,80,80,-64,-64],[-64,-64,80,80,-64],[0]*5,color=MUTE,lw=.8,zorder=1)
    ax.scatter([p[0] for p in G],[p[2] for p in G],[0]*len(G),s=1.1,c=BLUE,lw=0,depthshade=False,zorder=2,marker='s')
    ax.scatter([p[0] for p in T],[p[2] for p in T],[p[1] for p in T],s=1.1,c=ORANGE,lw=0,depthshade=False,zorder=3,marker='s',alpha=.55)
    ax.scatter([8],[8],[100],s=60,marker='*',c=RED,lw=0,zorder=4,depthshade=False)
    ax.set_xlim(-64,80); ax.set_ylim(-64,80); ax.set_zlim(0,100); ax.set_box_aspect((144,144,100),zoom=1.12); ax.view_init(22,-58); ax.axis('off')
    ax.text2D(.5,1.0,title,transform=ax.transAxes,ha='center',va='top',weight='bold',fontsize=14,color=c)
    ax.text2D(.5,.11,f'{len(G):,} on the ground\n{len(T):,} in the air',transform=ax.transAxes,ha='center',va='top',fontsize=12.5,color=INK)
f=plt.figure(figsize=(W,5.6))
for i,(n,t,c) in enumerate((('main','Main',INK),('pr2','1 + 2',INK),('pr4','4 alone',INK),('stack','All three',RED))):
    panel(f.add_axes([.0+.5*(i%2),.55-.48*(i//2),.5,.44],projection='3d'),n,t,'',c)
save(f,'visited')
f=plt.figure(figsize=(W,3.3)); panel(f.add_axes([0,.02,.5,.94],projection='3d'),'stack','All three','',INK); panel(f.add_axes([.5,.02,.5,.94],projection='3d'),'handover','With the handover','',BLUE); save(f,'handover')

# ---- the smallest case: 9 x 9 floor, from above and from the side
f=plt.figure(figsize=(W,5.6))
a=f.add_axes([.02,.44,.96,.52]); a.set_aspect('equal'); a.axis('off'); a.set_xlim(3.3,19.3); a.set_ylim(12.7,3.3)
for x in range(4,13):
    for z in range(4,13): a.add_patch(Rectangle((x-.5,z-.5),1,1,fc='#ebe9e6',ec='white',lw=1.5))
def sq(ax,x,z,c,t,tc='white'): ax.add_patch(Rectangle((x-.5,z-.5),1,1,fc=c,ec='white',lw=1.5)); ax.text(x,z,t,ha='center',va='center',color=tc,weight='bold',fontsize=14)
sq(a,8,8,BLUE,'S'); sq(a,8,7,BLUE,'1'); sq(a,8,6,BLUE,'2'); sq(a,8,5,RED,'3')
a.annotate('Step 3: rule 1 stops here.\nOpen ground, not towards\nthe goal, so parked.',(8.6,5),(13,5.4),va='center',arrowprops=dict(arrowstyle='-',color=INK),fontsize=13)
a.annotate('Rule 1 allows\ntwo steps',(8.6,6.8),(13,8.5),va='center',arrowprops=dict(arrowstyle='-',color=INK),fontsize=13)
a.set_title('From above: a floor of 9 × 9',fontsize=13,weight='bold',pad=2)
b=f.add_axes([.02,.0,.96,.40]); b.set_aspect('equal'); b.axis('off'); b.set_xlim(3.3,19.3); b.set_ylim(-.9,5.0)
for x in range(4,13): b.add_patch(Rectangle((x-.5,-.5),1,1,fc='#ebe9e6',ec='white',lw=1.5))
sq(b,8,0,RED,'3'); 
for y in (1,2): b.add_patch(Rectangle((8.5,y-.5),1,1,fc=ORANGE,ec='white',lw=1.5))
b.add_patch(Rectangle((7.5,2.5),1,1,fc='none',ec=ORANGE,lw=2,ls='--')); b.text(8,3,'?',ha='center',va='center',weight='bold',fontsize=14,color=ORANGE)
b.annotate('A block placed here?\nCost so far 49.1',(8.6,3.15),(13,3.6),va='center',arrowprops=dict(arrowstyle='-',color=INK),fontsize=13)
b.annotate('A tower from 3 to here:\n45.8 if 3 was walked to,\n58.4 as rule 4 sees it',(8.6,0.1),(13,1.0),va='center',arrowprops=dict(arrowstyle='-',color=INK),fontsize=13)
b.set_title('From the side, through square 3',fontsize=13,weight='bold',pad=0)
save(f,'smallest')
