#!/usr/bin/env python3
"""Aggregate-only observation template; input contains anonymous synthetic/approved deltas.
Not the production D/E collector and does not select/replace a historical fixed cohort."""
import argparse, json, math, statistics, re
from pathlib import Path

FIELDS={"hours","actions","research_total","research_delta","deaths","resources"}
def finite(v):return type(v) in (int,float) and math.isfinite(v)
def summarize(rows, min_hours, min_actions):
    assert isinstance(rows,list) and 0<=len(rows)<=10000
    active=[]
    for r in rows:
        assert isinstance(r,dict) and set(r)==FIELDS, "unexpected/private input field"
        assert all(finite(r[k]) and r[k]>=0 for k in ("hours","actions","research_total","research_delta","deaths"))
        assert all(type(r[k]) is int for k in ("actions","research_total","research_delta","deaths"))
        assert isinstance(r["resources"],dict) and all(re.fullmatch("[a-z0-9_]{1,64}",k) and type(v) is int and v>=0 for k,v in r["resources"].items())
        if r["hours"]>0 and r["hours"]>=min_hours and r["actions"]>=min_actions:active.append(r)
    result={"candidate_count":len(rows),"effective_count":len(active),"excluded_count":len(rows)-len(active)}
    if not active:return {**result,"status":"insufficient_active_sample","note":"use a reviewed historical baseline or collect more; do not auto-tune"}
    med=statistics.median
    resources=set().union(*(r["resources"] for r in active))
    result.update(status="observed",hours_total=round(sum(r["hours"] for r in active),3),
        research_total_median=med(r["research_total"] for r in active),
        research_total_max=max(r["research_total"] for r in active),
        research_delta_median=med(r["research_delta"] for r in active),
        deaths_per_hour_median=round(med(r["deaths"]/r["hours"] for r in active),3),
        resource_total={k:sum(r["resources"].get(k,0) for r in active) for k in sorted(resources)})
    return result

def selftest():
    def row(h,a,r,new,d,s):return dict(hours=h,actions=a,research_total=r,research_delta=new,deaths=d,resources={"string":s})
    rows=[row(2,100,50,8,2,10),row(1,20,15,2,1,2),row(3,0,10,0,0,0)]
    got=summarize(rows,0.5,1);assert got["effective_count"]==2 and got["research_total_max"]==50 and got["resource_total"]["string"]==12
    assert summarize(rows,0.5,101)["status"]=="insufficient_active_sample"
    try:summarize([{**rows[0],"player_id":"not-allowed"}],0.5,1)
    except AssertionError:pass
    else:raise AssertionError("identity field accepted")
    print("ACTIVITY_SUMMARY_PASS synthetic strongest included; idle excluded; identifier field rejected; fallback condition")

if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--input",type=Path)
    p.add_argument("--min-hours",type=float)
    p.add_argument("--min-actions",type=int)
    p.add_argument("--self-test",action="store_true")
    a=p.parse_args()
    if a.self_test:selftest()
    else:
        if not a.input or a.min_hours is None or a.min_actions is None or not finite(a.min_hours) or a.min_hours<0 or a.min_actions<1:p.error("provide input and explicit observation thresholds")
        print(json.dumps(summarize(json.loads(a.input.read_text()),a.min_hours,a.min_actions),ensure_ascii=False,indent=2))
