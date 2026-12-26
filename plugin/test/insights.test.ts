import test from 'node:test';
import assert from 'node:assert/strict';
import { createTools } from '../server/tools.ts';

const handoff={takeOver:async()=>({}),release:async()=>({})};

test('health summaries and trends preserve multi-month values, missing metrics, sleep and workouts',async()=>{
  const start=Date.parse('2024-10-03T00:00:00Z')/1000,day=86400;
  const days=Array.from({length:180},(_,i)=>({
    date:new Date((start+i*day)*1000).toISOString().slice(0,10),
    steps:i<90?1000:2000+20*(i-90),active_calories:i<90?100:200,calories:i<90?1800:2000,
    distance_m:i<90?1000:2500,standing_hours:i<90?5:i%2?null:0,resting_hr:i<90?60:null,
    avg_hr:i<90?70:75,min_hr:i<90?50:48,max_hr:i<90?120:140,avg_spo2:i<90?98:undefined,
    min_spo2:i<90?92:0,avg_stress:i<90?0:20,max_stress:i<90?40:80,sleep_minutes:i<90?360:420,
    deep_minutes:i<90?60:90,light_minutes:240,rem_minutes:i<90?60:90,awake_minutes:i<90?null:0,
    extra:'ignored',
  }));
  const sessions=days.map((d,i)=>({date:d.date,bed_time:start+i*day-(i<90?3600:7200),wakeup_time:start+i*day+18000,tz_offset:0,finished:true}));
  const workouts=days.flatMap((d,i)=>i<90
    ? i%30===0?[{date:d.date,sport:'walk',start:start+i*day,end:start+i*day+1800}]:[]
    : i%15===0?[{date:d.date,sport:i%30===0?'run':'walk',start:start+i*day,end:start+i*day+1800,active_seconds:i%30===0?1200:null}]:[]);
  const calls:string[]=[];
  const tools=createTools(async path=>{
    calls.push(path);
    const [route,query]=path.split('?'),params=new URLSearchParams(query),from=params.get('from')!,to=params.get('to')!;
    if(route==='health/days') return {days:days.filter(d=>d.date>=from&&d.date<=to)};
    if(route==='health/sleep') {
      const selected=sessions.filter(s=>s.date>=from&&s.date<=to);
      return {sessions:[...selected,{...selected[0],finished:false},{...selected[0],nap:true},{...selected[0],total_minutes:60}]};
    }
    assert.equal(route,'health/workouts');return {workouts:workouts.filter(w=>w.date>=from&&w.date<=to)};
  },handoff,()=> '2025-04-01');
  const args={start_date:'2025-01-01',end_date:'2025-03-31'};
  assert.deepEqual(await tools.health_period_summary(args),{
    period:{start:'2025-01-01',end:'2025-03-31',days:90},
    previous_period:{start:'2024-10-03',end:'2024-12-31',days:90},
    current:{days_with_data:90,steps_total:260100,steps_per_day_avg:2890,active_calories_kcal_per_day_avg:200,
      distance_km_total:225,standing_hours_per_day_avg:0,resting_hr_bpm_avg:null,avg_hr_bpm:75,min_hr_bpm:48,max_hr_bpm:140,
      stress_score_avg:20,spo2_pct_avg:null,sleep_nights:90,sleep_minutes_per_night_avg:420,
      bedtime_local_avg:'22:00',bedtime_std_dev_minutes:0,wake_time_local_avg:'05:00',
      workouts:6,workout_active_minutes_total:150,workouts_by_sport:{run:{count:3,active_minutes:60},walk:{count:3,active_minutes:90}}},
    previous:{days_with_data:90,steps_total:90000,steps_per_day_avg:1000,active_calories_kcal_per_day_avg:100,
      distance_km_total:90,standing_hours_per_day_avg:5,resting_hr_bpm_avg:60,avg_hr_bpm:70,min_hr_bpm:50,max_hr_bpm:120,
      stress_score_avg:0,spo2_pct_avg:98,sleep_nights:90,sleep_minutes_per_night_avg:360,
      bedtime_local_avg:'23:00',bedtime_std_dev_minutes:0,wake_time_local_avg:'05:00',
      workouts:3,workout_active_minutes_total:90,workouts_by_sport:{walk:{count:3,active_minutes:90}}},
    change:{days_with_data:0,steps_total:170100,steps_per_day_avg:1890,active_calories_kcal_per_day_avg:100,
      distance_km_total:135,standing_hours_per_day_avg:-5,avg_hr_bpm:5,stress_score_avg:20,sleep_nights:0,
      sleep_minutes_per_night_avg:60,bedtime_std_dev_minutes:0,workouts:3,workout_active_minutes_total:60,
      bedtime_shift_minutes:-60,wake_time_shift_minutes:0},
    notes:["resting_hr is missing; it comes from the watch's daily summary. avg_hr_bpm and min_hr_bpm come from minute readings.",
      'Unfinished sleep sessions left out: 1 in this period, 1 in the previous one.'],
  });
  assert.deepEqual(await tools.health_trend({...args,metric:'steps'}),{
    metric:'steps',unit:'steps',start:'2025-01-01',end:'2025-03-31',days_in_range:90,days_with_data:90,
    mean:2890,min:{date:'2025-01-01',value:2000},max:{date:'2025-03-31',value:3780},first_half_mean:2440,second_half_mean:3340,
    slope_per_week:140,slope_standard_error_per_week:0,fitted_change:1780,direction:'up',
    weekly:[
      {week_start:'2024-12-30',mean:2040,days:5},{week_start:'2025-01-06',mean:2160,days:7},
      {week_start:'2025-01-13',mean:2300,days:7},{week_start:'2025-01-20',mean:2440,days:7},
      {week_start:'2025-01-27',mean:2580,days:7},{week_start:'2025-02-03',mean:2720,days:7},
      {week_start:'2025-02-10',mean:2860,days:7},{week_start:'2025-02-17',mean:3000,days:7},
      {week_start:'2025-02-24',mean:3140,days:7},{week_start:'2025-03-03',mean:3280,days:7},
      {week_start:'2025-03-10',mean:3420,days:7},{week_start:'2025-03-17',mean:3560,days:7},
      {week_start:'2025-03-24',mean:3700,days:7},{week_start:'2025-03-31',mean:3780,days:1},
    ],notes:[],
  });
  assert.deepEqual(calls,[
    'health/sleep?from=2025-01-01&to=2025-03-31','health/days?from=2025-01-01&to=2025-03-31',
    'health/workouts?from=2025-01-01&to=2025-03-31','health/sleep?from=2024-10-03&to=2024-12-31',
    'health/days?from=2024-10-03&to=2024-12-31','health/workouts?from=2024-10-03&to=2024-12-31',
    'health/days?from=2025-01-01&to=2025-03-31',
  ]);
});

test('health parsing still rejects malformed rows and reads fresh values on every call',async()=>{
  let days:unknown=[{date:'2025-01-01',steps:null}];
  const tools=createTools(async()=>({days}),handoff,()=> '2025-04-01');
  const args={start_date:'2025-01-01',end_date:'2025-03-31',metric:'steps'};
  assert.deepEqual(await tools.health_trend(args),{
    metric:'steps',unit:'steps',start:'2025-01-01',end:'2025-03-31',days_in_range:90,days_with_data:0,
    notes:['No steps values in this range.'],
  });
  for(const invalid of [null,{},[null],[{date:'2025-01-01',steps:'10'}],[{date:'2025-01-01',avg_hr:'70'}],
    [{date:'2025-01-01',steps:NaN}],[{date:'2025-01-01',steps:Infinity}]]) {
    days=invalid;
    await assert.rejects(tools.health_trend(args),{name:'ZodError'});
  }
  days=[{date:'2025-01-01',steps:0}];
  assert.deepEqual(await tools.health_trend(args),{
    metric:'steps',unit:'steps',start:'2025-01-01',end:'2025-03-31',days_in_range:90,days_with_data:1,
    mean:0,min:{date:'2025-01-01',value:0},max:{date:'2025-01-01',value:0},first_half_mean:0,second_half_mean:null,
    slope_per_week:null,slope_standard_error_per_week:null,fitted_change:null,direction:null,
    weekly:[{week_start:'2024-12-30',mean:0,days:1}],
    notes:['Only 1 days have steps; at least 7 are needed for a trend.'],
  });
});
