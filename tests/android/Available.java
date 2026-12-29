package local;
import org.robolectric.pluginapi.Sdk;
import org.robolectric.plugins.DefaultSdkProvider;
import org.robolectric.internal.dependency.DependencyResolver;
import java.util.TreeMap;
public class Available extends DefaultSdkProvider {
    public Available(DependencyResolver dep) { super(dep); }
    @Override protected void populateSdks(TreeMap<Integer,Sdk> sdks) {
        super.populateSdks(sdks);
        sdks.keySet().removeIf(k -> k!=30);
    }
}
