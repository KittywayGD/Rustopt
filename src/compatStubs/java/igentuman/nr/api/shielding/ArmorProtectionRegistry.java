package igentuman.nr.api.shielding;

public final class ArmorProtectionRegistry {
    public record Protection(double xray, double alpha, double beta, double neutron, boolean protectsFromGas) {
        public static final Protection NONE = new Protection(0, 0, 0, 0, false);
    }
}
