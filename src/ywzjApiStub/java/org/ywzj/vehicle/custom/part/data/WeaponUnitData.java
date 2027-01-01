package org.ywzj.vehicle.custom.part.data;

public class WeaponUnitData {
    public enum FiringMode {
        SINGLE, FULL_SALVO
    }

    public enum OpticalSightType {
        NONE, OPERATOR, OPTICAL_SCOPE, CRT, CUSTOM
    }

    public boolean withStabilizer() { return false; }
    public boolean withThermalImager() { return false; }
    public float getZoomMin() { return 1.0f; }
    public float getZoomMax() { return 1.0f; }
}
