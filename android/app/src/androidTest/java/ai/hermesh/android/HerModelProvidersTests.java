package ai.hermesh.android;

import org.json.JSONObject;

final class HerModelProvidersTests {
    public static void main(String[] args) throws Exception { run(); }

    static void run() throws Exception {
        HerModelProviders.Catalog result = HerModelProviders.read(new JSONObject("""
                {"subscription":"connected","providers":[
                  {"name":"Fixture Provider","credential":"config","kind":"custom","shown":1,"total":3,
                   "refresh":"failed","fetchedAt":1735689600000,"modelsOmitted":true,"models":[
                     {"name":"Visible Model","available":true,"shown":true,"default":true},
                     {"name":"Retired Model","available":false,"shown":false,"deprecated":true}
                   ]},
                  {"name":"Fixture Plan","credential":"missing","kind":"plan","shown":0,"total":0,"models":[]},
                  {"name":"Unreported"}]}
                """));
        require(result != null && "connected".equals(result.subscription()) && result.providers().size() == 3,
                "model diagnostics keep subscription and independent provider rows");
        HerModelProviders.Provider p = result.providers().get(0);
        require(p.name().equals("Fixture Provider") && p.group().equals("configured")
                        && p.shown() == 1 && p.total() == 3 && p.refresh().equals("failed")
                        && p.fetchedAt() == 1735689600000L && p.modelsOmitted(),
                "the catalog detail preserves reported counts, update state and incomplete lists");
        require(p.models().get(0).available() && p.models().get(0).shown() && p.models().get(0).currentDefault()
                        && !p.models().get(1).available() && !p.models().get(1).shown() && p.models().get(1).deprecated(),
                "being available, shown in the menu, preferred, and retired are different fields");
        require(result.providers().get(1).group().equals("missing")
                        && result.providers().get(2).group().equals("unknown"),
                "unknown is not reported as a missing credential");
        require(HerModelProviders.read(new JSONObject()) == null, "an unavailable list is not an empty catalog");
    }

    private static void require(boolean valid, String description) {
        if (!valid) throw new AssertionError(description);
    }
}
