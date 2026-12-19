import io.github.mans230.rdpmonitor.GoogleMonitorActivityKt;
import io.github.mans230.rdpmonitor.MachinePickerKt;
import java.util.*;
import java.util.function.Supplier;
import java.util.stream.*;
import java.io.*;
import java.util.zip.GZIPOutputStream;

// Standalone JVM comparison of the actual Kotlin functions. No Android framework, network or credentials.
public class MonitorBench {
    static volatile Object sink;
    static String points(int count, int step) {
        return IntStream.rangeClosed(1,count).mapToObj(i ->
            "{\"t\":"+(1800000000-(count-i)*step)+",\"c\":"+(i*7%990/10.0)+",\"r\":"+(i*13%740/10.0)+"}"
        ).collect(Collectors.joining(",","[","]"));
    }
    static void run(String name, String data, int batch, boolean directory) throws Exception {
        Supplier<Object> f = directory ? () -> MachinePickerKt.decodeMachines(data)
            : () -> GoogleMonitorActivityKt.decodeOverview(data,1800000001000L);
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) { gzip.write(data.getBytes(java.nio.charset.StandardCharsets.UTF_8)); }
        for (int i = 0; i < batch*12; i++) sink = f.get();
        for (int n=0; n<31; n++) {
            long start = System.nanoTime();
            for(int j=0;j<batch;j++) sink=f.get();
            long elapsed=System.nanoTime()-start;
            System.out.printf(Locale.ROOT,"%s,%d,%d,%d,%d,%.3f%n",name,data.length(),bytes.size(),batch,n,elapsed/1e3/batch);
        }
    }
    public static void main(String[] args) throws Exception {
        boolean old = args[0].equals("before");
        String base = """
            {"ts":1800000000,"sample_age":1,"hostname":"VM-1","uptime_s":222777,"cpu":{"pct":38.1},"ram":{"pct":51.1,"used":4387454321,"total":8589934592},"down_bps":51000,"up_bps":10120,"sessions":[{}],"disks":[{"mount":"C:","pct":48.2,"total":100000000000,"free":51800000000}]
            """.trim();
        String history = ",\"points\":"+points(1441,60)+",\"live_history\":"+points(151,2);
        String net = ",\"network\":{\"as_of\":1800000000,\"sampled_at\":1800000000,\"status\":\"measured\",\"points\":"+
            IntStream.range(0,150).mapToObj(i -> "{\"start\":"+(1799999700+2*i)+",\"t\":"+(1799999702+2*i)+",\"seconds\":2,\"down_bytes\":"+(2000*i)+",\"up_bytes\":"+(500*i)+"}").collect(Collectors.joining(",","[","]}"));
        String full = base+history+net+"}";
        String directory = IntStream.range(1,33).mapToObj(i ->
            String.format(Locale.ROOT,"{\"id\":\"%032x\",\"name\":\"VM-%d\",\"online\":true,\"cpu\":32.1,\"ram\":48.9}",i,i))
            .collect(Collectors.joining(",","{\"machines\":[","]}"));
        System.out.println("case,bytes,gzip,batch,round,us");
        run("full",full,6,false);
        run("history",old?full:base+history+"}",6,false);
        run("network",old?full:base+net+"}",old?6:40,false);
        run("home",old?full:base+"}",old?6:300,false);
        run("directory",directory,100,true);
    }
}
