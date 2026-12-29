package io.wasteland.progression;
import io.wasteland.progression.api.*;
public final class RegionPausePolicyTest {
 public static void main(String[] args){
  assert RegionManager.effectiveOperational(RegionOperationalState.ACTIVE,false)==RegionOperationalState.ACTIVE;
  assert RegionManager.effectiveOperational(RegionOperationalState.ACTIVE,true)==RegionOperationalState.PAUSED;
  assert RegionManager.effectiveOperational(RegionOperationalState.FAULT_PAUSED,true)==RegionOperationalState.FAULT_PAUSED;
  var snap=new RegionSnapshot("test","test",RegionState.RESTORED,RegionManager.effectiveOperational(RegionOperationalState.ACTIVE,true),"NONE","",true,true,"wasteland",0,0,0,24,56,24,true,true,"VERIFIED");
  assert !snap.isRestoredFeaturesActive()&&!snap.isRestoredSafeZoneActive();
  System.out.println("REGION PAUSE POLICY 4 PASS");
 }
}
