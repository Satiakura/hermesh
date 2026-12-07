package ai.hermesh.android;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.List;

final class ProfilesTests {
    private ProfilesTests() {}

    static void check() throws Exception {
        List<ProfilesPage.Profile> paired = ProfilesPage.readProfiles(new JSONObject("""
                {"profiles":[
                  {"id":"signed-out","ownerId":"o_saved","relayUrl":"https://other.example:8443/auth?q=secret","signedOut":true},
                  {"id":"active","ownerId":"o_active","relayUrl":"https://user:hidden@relay.example/path?token=hidden","account":"Example","current":true},
                  {"id":"abandoned","relayUrl":"https://nowhere.example"}
                ]}
                """));
        require(paired.size() == 2 && "active".equals(paired.get(0).id()), "current profile first; unused slot omitted");
        require(paired.get(1).signedOut() && "other.example:8443".equals(paired.get(1).relayHost()),
                "signed-out profile remains selectable with a readable host");
        require("relay.example".equals(paired.get(0).relayHost()), "relay credentials, path and query are never displayed");
        require(ProfilesPage.canAdd(paired), "a configured account can add another profile");

        List<ProfilesPage.Profile> unfinished = ProfilesPage.readProfiles(new JSONObject("""
                {"profiles":[{"id":"current","current":true},
                  {"id":"old","ownerId":"o_old","relayUrl":"https://relay.example"}]}
                """));
        require(unfinished.size() == 2 && !ProfilesPage.canAdd(unfinished),
                "an unfinished profile is reused; existing profiles can still be reached");
        rejected("""
                {"profiles":[{"id":"duplicate","current":true},{"id":"duplicate","ownerId":"o_copy"}]}
                """);
        rejected("""
                {"profiles":[{"id":"first","current":true},{"id":"second","current":true}]}
                """);
        rejected("""
                {"profiles":[{"id":"ambiguous","ownerId":"o_none"}]}
                """);
    }

    private static void rejected(String raw) throws Exception {
        try {
            ProfilesPage.readProfiles(new JSONObject(raw));
        } catch (JSONException expected) {
            return;
        }
        throw new AssertionError("Malformed account list was accepted.");
    }

    public static void main(String[] args) throws Exception {
        check();
    }

    private static void require(boolean result, String description) {
        if (!result) throw new AssertionError("Profiles: " + description);
    }
}
