INCLUDE PERFETTO MODULE sched.with_context;
INCLUDE PERFETTO MODULE linux.cpu.frequency;

CREATE OR REPLACE PERFETTO TABLE startup_window AS
SELECT min(CASE WHEN msg GLOB 'launch: decision start *' THEN ts-cast(substr(msg,24) AS integer)*1000000 END) ts,
       min(CASE WHEN msg GLOB 'launch: ready marker *' THEN ts END) end_ts,
       sum(msg GLOB 'launch: decision start *') starts,
       sum(msg GLOB 'launch: ready marker *') ready_markers
FROM android_logs WHERE tag='Phoshdroid' AND ts BETWEEN trace_start() AND trace_end();
CREATE OR REPLACE PERFETTO TABLE startup_uid AS
SELECT min(uid) uid, count(DISTINCT uid) uid_count FROM process WHERE name='com.phoshdroid.app';
SELECT 'window' result, w.*, u.*, (end_ts-ts)/1e6 wall_ms FROM startup_window w CROSS JOIN startup_uid u;
SELECT 'trace_loss' result,name,value FROM stats WHERE value>0 AND (severity='data_loss' OR name GLOB '*overwritten*' OR name GLOB '*discarded*');

CREATE OR REPLACE PERFETTO TABLE startup_phases AS
WITH boundaries AS (
 SELECT 'host and guest setup' name,ts FROM startup_window
 UNION ALL SELECT 'Cage startup',min(p.start_ts) FROM process p CROSS JOIN startup_window w CROSS JOIN startup_uid u
   WHERE p.uid=u.uid AND p.name='cage' AND p.start_ts BETWEEN w.ts AND w.end_ts
 UNION ALL SELECT 'compositor startup',min(p.start_ts) FROM process p CROSS JOIN startup_window w CROSS JOIN startup_uid u
   WHERE p.uid=u.uid AND p.name GLOB '*Hyprland' AND p.start_ts BETWEEN w.ts AND w.end_ts
 UNION ALL SELECT 'main shell startup',min(p.start_ts) FROM process p CROSS JOIN startup_window w CROSS JOIN startup_uid u
   WHERE p.uid=u.uid AND p.cmdline='quickshell -n -p /usr/share/omarchy/shell' AND p.start_ts BETWEEN w.ts AND w.end_ts
 UNION ALL SELECT 'ready',end_ts FROM startup_window
), spans AS (SELECT name,ts,lead(ts) OVER (ORDER BY ts)-ts dur FROM boundaries WHERE ts IS NOT NULL)
SELECT * FROM spans WHERE dur>0;

CREATE OR REPLACE PERFETTO TABLE startup_app_sched AS
SELECT s.ts,IIF(s.dur=-1,trace_end()-s.ts,s.dur) dur,s.cpu,s.upid,s.utid,s.process_name,s.thread_name,p.cmdline
FROM sched_with_thread_process s JOIN process p USING(upid) CROSS JOIN startup_uid u
WHERE p.uid=u.uid AND s.dur!=0;
CREATE OR REPLACE PERFETTO TABLE startup_phase_cores AS
SELECT p.*,c.cpu FROM startup_phases p CROSS JOIN (SELECT DISTINCT cpu FROM cpu) c;
DROP TABLE IF EXISTS startup_phase_sched;
CREATE VIRTUAL TABLE startup_phase_sched USING SPAN_JOIN(startup_app_sched PARTITIONED cpu,startup_phase_cores PARTITIONED cpu);

SELECT 'phase' result,p.name,(p.ts-w.ts)/1e6 start_ms,p.dur/1e6 wall_ms,
       coalesce(sum(s.dur),0)/1e6 app_cpu_ms,
       coalesce(sum(CASE WHEN s.process_name GLOB '*libproot.so*' THEN s.dur ELSE 0 END),0)/1e6 proot_cpu_ms
FROM startup_phases p CROSS JOIN startup_window w LEFT JOIN startup_phase_sched s USING(name)
GROUP BY p.name ORDER BY p.ts;
SELECT 'phase_core' result,name,cpu,sum(dur)/1e6 app_cpu_ms FROM startup_phase_sched GROUP BY name,cpu ORDER BY ts,cpu;
SELECT 'phase_process' result,name,process_name,hex(cmdline) command_hex,sum(dur)/1e6 cpu_ms
FROM startup_phase_sched GROUP BY name,upid ORDER BY ts,cpu_ms DESC;

CREATE OR REPLACE PERFETTO TABLE startup_critical_threads AS
SELECT t.utid,p.pid,p.name process_name,p.cmdline,t.name thread_name
FROM thread t JOIN process p USING(upid) CROSS JOIN startup_uid u CROSS JOIN startup_window w
WHERE p.uid=u.uid AND t.is_main_thread AND p.start_ts BETWEEN w.ts AND w.end_ts AND
 (p.name GLOB '*libproot.so*' OR p.name GLOB '*Hyprland' OR p.name='cage' OR
  p.cmdline='quickshell -n -p /usr/share/omarchy/shell');
CREATE OR REPLACE PERFETTO TABLE startup_critical_states AS
SELECT s.ts,IIF(s.dur=-1,trace_end()-s.ts,s.dur) dur,s.utid,s.state,s.io_wait,s.blocked_function,
       t.process_name,t.cmdline,t.thread_name,t.pid
FROM thread_state s JOIN startup_critical_threads t USING(utid) WHERE s.dur!=0;
CREATE OR REPLACE PERFETTO TABLE startup_phase_threads AS
SELECT p.*,t.utid FROM startup_phases p CROSS JOIN startup_critical_threads t;
DROP TABLE IF EXISTS startup_phase_states;
CREATE VIRTUAL TABLE startup_phase_states USING SPAN_JOIN(startup_critical_states PARTITIONED utid,startup_phase_threads PARTITIONED utid);
SELECT 'thread_state' result,name,process_name,hex(cmdline) command_hex,pid,state,sum(dur)/1e6 state_ms,
       sum(CASE WHEN io_wait=1 THEN dur ELSE 0 END)/1e6 io_wait_ms,
       sum(CASE WHEN io_wait IS NOT NULL THEN dur ELSE 0 END)/1e6 io_classified_ms
FROM startup_phase_states GROUP BY name,utid,state ORDER BY ts,utid,state_ms DESC;

CREATE OR REPLACE PERFETTO TABLE startup_bins AS
WITH RECURSIVE bins(ts) AS (
 SELECT ts FROM startup_window
 UNION ALL SELECT bins.ts+1000000000 FROM bins CROSS JOIN startup_window w WHERE bins.ts+1000000000<w.end_ts
)
SELECT bins.ts,min(1000000000,w.end_ts-bins.ts) dur,cast((bins.ts-w.ts)/1000000000 AS integer) second
FROM bins CROSS JOIN startup_window w;
CREATE OR REPLACE PERFETTO TABLE startup_bins_cores AS
SELECT b.*,c.cpu FROM startup_bins b CROSS JOIN (SELECT DISTINCT cpu FROM cpu) c;
DROP TABLE IF EXISTS startup_bin_sched;
CREATE VIRTUAL TABLE startup_bin_sched USING SPAN_JOIN(startup_app_sched PARTITIONED cpu,startup_bins_cores PARTITIONED cpu);
SELECT 'second_core' result,second,cpu,sum(dur)/1e6 app_cpu_ms FROM startup_bin_sched GROUP BY second,cpu ORDER BY second,cpu;
SELECT 'second_process' result,second,process_name,hex(cmdline) command_hex,sum(dur)/1e6 cpu_ms
FROM startup_bin_sched GROUP BY second,upid ORDER BY second,cpu_ms DESC;

CREATE OR REPLACE PERFETTO TABLE startup_frequencies AS
SELECT ts,IIF(dur=-1,trace_end()-ts,dur) dur,cpu,freq FROM cpu_frequency_counters WHERE dur!=0;
DROP TABLE IF EXISTS startup_phase_frequency;
CREATE VIRTUAL TABLE startup_phase_frequency USING SPAN_JOIN(startup_frequencies PARTITIONED cpu,startup_phase_cores PARTITIONED cpu);
SELECT 'frequency' result,name,cpu,sum(freq*1.0*dur)/sum(dur) average_khz,sum(dur)/1e6 covered_ms
FROM startup_phase_frequency GROUP BY name,cpu ORDER BY ts,cpu;
SELECT 'core' result,cpu,cluster_id,capacity FROM cpu ORDER BY cpu;

SELECT 'traced_stop_count' result,name,process_name,pid,count(*) intervals,sum(dur)/1e6 stopped_ms
FROM startup_phase_states WHERE state='t' GROUP BY name,utid ORDER BY name,pid;
