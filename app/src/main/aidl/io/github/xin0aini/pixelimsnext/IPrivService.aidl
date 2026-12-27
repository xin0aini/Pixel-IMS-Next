package io.github.xin0aini.pixelimsnext;

// Runs inside a Shizuku user service process as the shell uid.
interface IPrivService {
    void destroy() = 16777114;

    String getStatus() = 1;
    String setAutoDataSwitch(int subId, boolean enabled) = 2;
    String setCrossSim(int subId, boolean enabled) = 3;
    String injectCarrierList(String packagesCsv) = 4;
    String setIwlanExcluded(boolean excluded) = 5;
    String fixAll() = 6;
    String kickIwlan() = 7;
    String setWfc(int subId, boolean enabled) = 8;
    String setWfcRoaming(int subId, boolean enabled) = 9;
    String setImsFeature(int subId, String featureId, boolean enabled) = 10;
    String resetImsFeatures(int subId) = 11;
    String setCaptivePortalFix(boolean enabled) = 12;
    String setNetworkBlock(int subId, boolean enabled) = 13;
    String setImsFeatures(int subId, String featuresJson) = 14;
    String setCaptivePortalPreset(String presetId) = 15;
    String applyCarrierFill(int subId, String itemsJson) = 16;
    String rollbackCarrierFill(int subId, String itemsJson, boolean onlyOverrides) = 17;
}
