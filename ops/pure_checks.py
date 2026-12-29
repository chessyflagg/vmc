#!/usr/bin/env python3
"""Run representative dependency-free Java policies against current sources."""
import argparse, subprocess, tempfile
from pathlib import Path
import dev
ROOT=dev.ROOT

def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument("--jdk",type=Path);a=p.parse_args()
    javac=dev.java_path(a.jdk,compiler=True);java=dev.java_path(a.jdk)
    src="plugins/progression/src/io/wasteland/progression/";tests="plugins/progression/tests/";camp="plugins/tp-guard/"
    paths=[src+"FarmBalancePolicy.java",tests+"FarmBalancePolicyTest.java",src+"CombatLootPolicy.java",src+"CombatLootLedger.java",tests+"CombatLootPolicyTest.java",camp+"CampState.java",camp+"CampStateTest.java"]
    with tempfile.TemporaryDirectory(prefix="vmc-policy-") as tmp:
        out=Path(tmp);subprocess.run([javac,"-encoding","UTF-8","-proc:none","-d",str(out),*(str(ROOT/i) for i in paths)],check=True)
        for name,args in [("io.wasteland.progression.FarmBalancePolicyTest",[]),("io.wasteland.progression.CombatLootPolicyTest",[str(out/"state")]),("io.wasteland.tpguard.CampStateTest",[])]:
            subprocess.run([java,"-ea","-cp",str(out),name,*args],check=True)
    print("PURE_POLICY_CHECKS_OK")
if __name__=="__main__":main()
