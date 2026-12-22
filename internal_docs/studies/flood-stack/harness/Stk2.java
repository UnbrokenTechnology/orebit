package com.orebit.mod.worldmodel.pathing;
import java.io.*; import java.util.*; import java.util.concurrent.ConcurrentHashMap;
import com.orebit.mod.pathfinding.blockpathfinder.*; import com.orebit.mod.pathfinding.regionpathfinder.*; import com.orebit.mod.worldmodel.hpa.*;
import net.minecraft.core.BlockPos; import net.minecraft.world.level.block.state.BlockState;
/** Stk OUT ROUNDS -Darms="name:flags;.." : headline + flood scenes, arms interleaved in one warm JVM. Row: scene, setting, arm, nodes, cost|partial|none, median CPU us */
public class Stk2 { static String[] N,A; static PrintWriter o; static int R; static boolean cold=true;
  interface F { BlockPathPlan go(); }
  static final java.util.regex.Pattern ONLY=java.util.regex.Pattern.compile(System.getProperty("only",".")); static final boolean COUNT=FloodCensus.ENABLED;
  static void time(String n,String how,F f){ if(!ONLY.matcher(n+" "+how).find()) return; if(COUNT){ if(cold) return; for(int i=0;i<A.length;i++){ try { Fc.clear(); Fc.sw(A[i]); } catch(Exception e){ throw new RuntimeException(e); } FloodCensus.reset(); f.go(); long[] c=FloodCensus.C; o.println(n+"\t"+how+"\t"+N[i]+"\tspots "+BlockPathfinder.lastExpansions()+"\toffground "+c[15]+"\tasked "+c[18]+"\tbetter "+c[23]+"\tparked "+(c[21]+c[34])+"\tdropped "+(c[22]+c[25])+"\tcand "+c[16]); } return; } int a=A.length; double[][] s=new double[a][R]; int[] nd=new int[a]; String[] c=new String[a]; int rounds=cold?2:R;
    for(int r=0;r<rounds;r++) for(int q=0;q<a;q++){ int i=(q+r)%a; try { Fc.clear(); Fc.sw(A[i]); } catch(Exception e){ throw new RuntimeException(e); } long t=Run.M.getCurrentThreadCpuTime(); int k=0; BlockPathPlan p; do { p=f.go(); k++; } while(Run.M.getCurrentThreadCpuTime()-t<(cold?30_000_000L:4_000_000L)); s[i][r]=(Run.M.getCurrentThreadCpuTime()-t)/1e3/k;
      nd[i]=BlockPathfinder.lastExpansions(); c[i]=p==null?"none":(BlockPathfinder.lastWasPartial()?"partial":String.format(Locale.ROOT,"%.1f",p.cost())); }
    if(cold) return; for(int i=0;i<a;i++){ Arrays.sort(s[i]); o.println(n+"\t"+how+"\t"+N[i]+"\t"+nd[i]+"\t"+c[i]+"\t"+String.format(Locale.ROOT,"%.1f",s[i][R/2])); } }
  static void scene(String n,ConcurrentHashMap<Long,NavSection[]> m,BlockPos s,BlockPos t,boolean dig,boolean place,int cap){
    var k=HiddenKitTest.caps(dig,place,cap,2f); var inv=dig?HiddenKitTest.iron(true):null;
    var box=RegionPathfinder.RegionBox.around(Game.r(s.getX()),RegionAddress.regionY(s.getY(),0,0),Game.r(s.getZ()),Game.r(t.getX()),RegionAddress.regionY(t.getY(),0,0),Game.r(t.getZ()),3);
    RegionCostField f=RegionPathfinder.costToGoalField(RegionGrid.headless(0,m),0,t,s,dig,place,k.safeFallDistance(),RegionMineModel.DEFAULT,RegionPlaceModel.DEFAULT,box);
    time(n,"wide",()->BlockPathfinder.findPath(NavGridView.overSections(0,m),s,t,k,null,HiddenKitTest.box(32),inv));
    time(n,"game",()->BlockPathfinder.findPath(NavGridView.overSections(0,m),s,t,k,null,Game.cap(s,t,16),inv,MovementContext.MODE_STANDING,null,0L,f,1,2)); }
  static boolean pl(int x,int y,int z,int h,int r){ return Game.pl(x,y,z,h,r); }
  static void all() throws Exception { BlockState S=HiddenKitTest.STONE,E=HiddenKitTest.AIR,L=HiddenKitTest.LADDER,D=HiddenKitTest.DIRT; BlockPos C=new BlockPos(8,0,8),B=new BlockPos(20,0,8);
    scene("platform 9 wide 30 up, below",Game.map((x,y,z)->y==0||pl(x,y,z,30,4)?S:E),C,new BlockPos(8,30,8),false,true,200000);
    scene("platform 9 wide 30 up, 12 aside",Game.map((x,y,z)->y==0||pl(x,y,z,30,4)?S:E),B,new BlockPos(8,30,8),false,true,200000);
    scene("platform 21 wide 30 up, below",Game.map((x,y,z)->y==0||pl(x,y,z,30,10)?S:E),C,new BlockPos(8,30,8),false,true,200000);
    scene("ladder from the ground",Game.map((x,y,z)->y==0||pl(x,y,z,30,4)?S:x==13&&z==8&&y>=2&&y<=30?L:E),B,new BlockPos(8,30,8),false,true,200000);
    scene("ladder hanging 15-30",Game.map((x,y,z)->y==0||pl(x,y,z,30,4)?S:x==13&&z==8&&y>=15&&y<=30?L:E),B,new BlockPos(8,30,8),false,true,200000);
    scene("cliff 12 high",Game.map((x,y,z)->y<=(x>=16?12:0)?D:E),new BlockPos(4,0,8),new BlockPos(24,12,8),true,true,200000);
    scene("gap 24 wide",Game.map((x,y,z)->y==0||y<=20&&(x<4||x>28)?S:E),new BlockPos(2,20,8),new BlockPos(30,20,8),false,true,200000);
    scene("open: flat walk 40",Game.map((x,y,z)->y==0?S:E),new BlockPos(-12,0,8),new BlockPos(28,0,20),true,true,200000);
    scene("open: stair hill",Game.map((x,y,z)->y<=Math.max(0,Math.min(20,x))?S:E),new BlockPos(-8,0,8),new BlockPos(30,20,8),true,true,200000);
    scene("open: wall 10 high with gap",Game.map((x,y,z)->y==0||(x==16&&y<=10&&z!=24)?S:E),new BlockPos(8,0,8),new BlockPos(26,0,8),true,true,200000);
    scene("goal 8 deep in wall",Game.map((x,y,z)->y==0||x>=16?S:E),C,new BlockPos(24,4,8),true,true,200000);
    int k=0; for(var c:Worlds.cases(0)){ if(!c.rock()||c.seed()>=8) continue; var g=Worlds.grid(c); time("cave "+c.seed(),"kit",()->BlockPathfinder.findPath(g,c.s(),c.t(),HiddenKitTest.caps(true,true,1500000,2f),c.conf(),c.bx(),HiddenKitTest.iron(true),-1,null,0L,null,0,0)); }
    for(var e:FloodScenes.all().values()){ var g=e.build(); time("flood "+e.name(),"kit",()->BlockPathfinder.findPath(g,e.start(),e.goal(),e.caps(),null)); } }
  public static void main(String[] a) throws Exception { HiddenKitTest.boot(); Run.sw(); String[] q=System.getProperty("arms").split(";"); N=new String[q.length]; A=new String[q.length]; for(int i=0;i<q.length;i++){ int j=q[i].indexOf(':'); N[i]=q[i].substring(0,j); A[i]=q[i].substring(j+1); }
    R=Integer.parseInt(a[1]); o=new PrintWriter(new FileWriter(a[0]),true); all(); cold=false; all(); System.exit(0); } }
