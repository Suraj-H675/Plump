package dev.plump.emulator;

/** Licensed, exact-ROM route pins for the disposable E4L experiment.
 * A DLDI reservation alone does not authorize SD provisioning.
 */
final class E4LFixtureCatalog {
    static final String PACKAGE = "dev.plump.emulator.e4general";
    static final class Entry {
        final String label, title, sha;
        final E4HProvisioning.RomProof proof;
        final E4LNativeStorage.Mode mode;
        final int sramBytes;
        Entry(String label,String title,String sha,E4LNativeStorage.Mode mode,int sramBytes,
              String patchedSha,int paddedBytes) {
            this.label=label; this.title=title; this.sha=sha; this.mode=mode; this.sramBytes=sramBytes;
            this.proof=patchedSha==null?null:new E4HProvisioning.RomProof(sha,patchedSha,paddedBytes);
        }
        String asset() { return "e4l-"+label+".nds"; }
        boolean sd() { return proof!=null; }
    }
    private static final Entry[] ENTRIES = {
        new Entry("input","CC0 Input (no SD)","109b7c302ade948e73b8b52081c37a380d8f1ea6a4c1be2cee062e1cd304482d", E4LNativeStorage.Mode.HOMEBREW_NO_DLDI_CANDIDATE,0,null,0),
        new Entry("nitro","NitroFS (no SD)","1cfcedb0d3f441abaa2fd7fec1ead4c76164368ef5b1faca6817593f555a10f3", E4LNativeStorage.Mode.HOMEBREW_DLDI_CANDIDATE,0,null,0),
        new Entry("cartridge","Synthetic EEPROM (no SD)","6d863811a7831129b06a0aa07db5955553b69b0fc4748f1fa6e3506de45d4f70", E4LNativeStorage.Mode.CARTRIDGE_CANDIDATE,8192,null,0),
        new Entry("example","BlocksDS save example","b95e477d2d31cb0b0ec17ccc76009da82a2c7335c8728f74f6670178896ca1e4", E4LNativeStorage.Mode.HOMEBREW_DLDI_CANDIDATE,0,"df25b4d13335d4fc9bf13739812e7d42e5833c4f5c39371301cab922e8aae91c",262144),
        new Entry("multi","CC0 multi-file save","5e14c63ddf9d7c1260105bc62f4674f0c11504de42ae795047bdb353acc0b642", E4LNativeStorage.Mode.HOMEBREW_DLDI_CANDIDATE,0,"06b60fc673004a17264c8e556bf342a3c44b668546c489ba966721e5996fbd40",524288)
    };
    static Entry[] entries(){return ENTRIES.clone();}
    static Entry byLabel(String label){for(Entry e:ENTRIES)if(e.label.equals(label))return e;return null;}
    static Entry bySha(String sha){for(Entry e:ENTRIES)if(e.sha.equals(sha))return e;return null;}
    static boolean allowlisted(String actual,String expected,boolean e4l,boolean coordinated) {
        return e4l && coordinated && PACKAGE.equals(actual) && PACKAGE.equals(expected);
    }
}
