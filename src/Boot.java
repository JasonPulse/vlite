import com.vsiptv.VLite.MainJFrame;
import com.vsiptv.VLite.NetworkService;
import com.vsiptv.VLite.VersionService;
import org.apache.catalina.startup.Tomcat;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * Headless entry point for Visionary VLite.
 *
 * The stock entry point (com.vsiptv.VLite.MainJFrame) is a Swing JFrame that only
 * starts the embedded Tomcat from its windowOpened event, so it cannot run without
 * an X display. Everything the web app actually needs is public static state on
 * MainJFrame plus a selected NIC on NetworkService, so we set that up directly and
 * start the same embedded Tomcat the GUI would have started.
 *
 * The vendor jar is never modified -- swapping in a new VLite release is a file copy.
 */
public class Boot {

    public static void main(String[] args) throws Exception {
        String port     = env("VLITE_PORT", "8080");
        // NOT the web UI login. MainJFrame.PASSWORD is the HTTP Basic password VLite uses
        // when it talks *to* the encoders/decoders (firmware POST, thumbnail fetch).
        // The UI login is hardcoded in User's static block: admin/admin, user1/user1,
        // user2/user2. It cannot be changed here.
        String devicePassword = env("VLITE_DEVICE_PASSWORD", "admin");
        String wantNic  = System.getenv("VLITE_INTERFACE");

        requireWritableWorkingDir();

        // Values MainJFrame's constructor would normally populate. The servlets read
        // these statics straight through to the JSPs.
        MainJFrame.PORT           = port;
        MainJFrame.PASSWORD       = devicePassword;
        MainJFrame.productString  = "Vision Lite";
        MainJFrame.companyString  = "Visionary Solutions, Inc.";
        MainJFrame.websiteString  = "www.vsicam.com";
        MainJFrame.imageString    = "vision.png";
        MainJFrame.copyRightString =
                "Copyright&copy Visionary Solutions, Inc. All Rights Reserved.";

        // The device firmware images are jar resources, so the jar version *is* the
        // firmware version. Log it up front: this is what a bulk update will push.
        System.out.println("[boot] bundled firmware  encoder=" + trim(VersionService.getEncoder_fw_version())
                + "  decoder=" + trim(VersionService.getDecoder_fw_version()));

        selectInterface(wantNic);

        Tomcat tomcat = new Tomcat();
        tomcat.setPort(Integer.parseInt(port));
        tomcat.setHostname("localhost");
        tomcat.getHost().setAppBase(".");
        tomcat.addWebapp("/", ".");
        tomcat.start();

        System.out.println("[boot] VLite listening on 0.0.0.0:" + port
                + " advertising " + NetworkService.getSelectedHostAddress());

        tomcat.getServer().await();
    }

    /**
     * VLite assumes its working directory is writable and never checks. It keeps
     * presets in ./Presets, unpacks the device firmware images into ., and Tomcat
     * compiles JSPs into ./tomcat.<port>. When the directory is read-only, nothing
     * complains until something deep in the app tries to open a file for writing --
     * saveNetworkInterface throws FileNotFoundException on "Presets/Interface",
     * which points at the wrong problem entirely.
     *
     * Check it once, up front, and say what to do about it.
     */
    private static void requireWritableWorkingDir() throws IOException {
        File presets = new File("Presets");
        if (!presets.isDirectory() && !presets.mkdirs()) {
            throw new IOException(workingDirHelp("could not create " + presets.getAbsolutePath()));
        }
        // The directory can exist and still be read-only, so prove it with a write.
        try {
            File probe = File.createTempFile("vlite-preflight", ".tmp", presets);
            probe.delete();
        } catch (IOException e) {
            throw new IOException(workingDirHelp("could not write inside " + presets.getAbsolutePath()), e);
        }
    }

    private static String workingDirHelp(String what) {
        return String.format(
                "VLite needs a writable working directory, but %s.%n"
              + "  working directory: %s%n"
              + "  running as user:   %s%n"
              + "If this is a mounted volume, the mount is probably owned by root while the%n"
              + "container runs unprivileged. Set the pod's securityContext.fsGroup to 10001%n"
              + "so the volume is group-writable:%n"
              + "  spec.template.spec.securityContext: { runAsUser: 10001, runAsGroup: 10001, fsGroup: 10001 }",
                what, System.getProperty("user.dir"), System.getProperty("user.name"));
    }

    /**
     * Discovery is multicast and binds to a specific local address, so the NIC choice
     * is functional, not cosmetic -- it decides which L2 segment gets probed.
     * discoverNetworkInterfaces() leaves the last interface it found selected, which is
     * the right answer whenever the container has exactly one non-loopback NIC.
     */
    private static void selectInterface(String want) throws Exception {
        List<String> nics = NetworkService.discoverNetworkInterfaces();
        if (nics.isEmpty()) {
            throw new IllegalStateException(
                    "No usable network interface found. VLite needs a real, non-virtual "
                  + "interface to send multicast discovery from.");
        }

        for (int i = 0; i < nics.size(); i++) {
            System.out.println("[boot] interface[" + i + "] " + nics.get(i));
        }

        if (want != null && !want.isEmpty()) {
            for (int i = 0; i < nics.size(); i++) {
                if (nics.get(i).contains(want)) {
                    NetworkService.selectNetworkInterfaceWithIndex(i);
                    System.out.println("[boot] selected interface[" + i + "] for VLITE_INTERFACE=" + want);
                    return;
                }
            }
            throw new IllegalStateException(
                    "VLITE_INTERFACE=" + want + " matched none of the discovered interfaces.");
        }

        System.out.println("[boot] selected " + NetworkService.getSelectedHostAddress()
                + " (default: last discovered). Set VLITE_INTERFACE to pin it.");
    }

    private static String trim(String s) {
        return s == null ? "unknown" : s.trim();
    }

    private static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isEmpty()) ? fallback : v;
    }
}
