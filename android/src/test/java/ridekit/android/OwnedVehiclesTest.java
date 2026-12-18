// SPDX-License-Identifier: AGPL-3.0-only
package ridekit.android;

import java.util.List;

public final class OwnedVehiclesTest {
    private static void require(boolean value) {
        if (!value) throw new AssertionError("Owner selection contract violated");
    }

    public static void main(String[] args) {
        NiuAccount.Owners initial = new NiuAccount.Owners();
        initial.add("shared", false, "");
        initial.add("implicit", "true", "");
        initial.add("numeric", 1, "");
        initial.add("absent", null, "");
        initial.add("null", true, "");
        initial.add("bad&sn=other", true, "");
        initial.add("conflict", true, "");
        initial.add("CONFLICT", false, "");
        initial.add("firstShared", false, "");
        initial.add("firstShared", true, "");
        initial.add("other", true, "");
        initial.add("other", true, "");
        initial.add("mine", true, "Bike");
        List<NiuAccount.Vehicle> choices = initial.list();
        require(choices.size() == 1);
        NiuAccount.Vehicle selected = choices.get(0);
        require(selected.label().equals("Bike") && !selected.toString().contains("mine"));
        try {
            choices.clear();
            throw new AssertionError("Mutable selection");
        } catch (UnsupportedOperationException expected) {
            require(choices.size() == 1);
        }

        NiuAccount.Owners fresh = new NiuAccount.Owners();
        fresh.add("another", true, "Bike");
        require(!fresh.stillOwns(selected));
        fresh.add("mine", true, "Renamed");
        require(fresh.stillOwns(selected));
        require(!choices.contains(fresh.list().get(1)));
        fresh.add("mine", false, "Renamed");
        require(!fresh.stillOwns(selected));
        System.out.println("Owner selection tests passed");
    }
}
