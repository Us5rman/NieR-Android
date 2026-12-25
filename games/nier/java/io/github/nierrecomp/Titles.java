package io.github.nierrecomp;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** The NieR releases this APK can run, told apart by the title ID in main.npdm. */
public final class Titles {
    public static final String US = "010056B015FE8000", ASIA = "0100B8E016F76000";

    private Titles() {}

    /** The title ID stored in an NPDM (its ACI0 section), or "" when the file is not a readable NPDM. */
    public static String read(File npdm) {
        try (RandomAccessFile file = new RandomAccessFile(npdm, "r")) {
            file.seek(0x70);
            long aci0 = Integer.reverseBytes(file.readInt()) & 0xffffffffL;
            file.seek(aci0);
            if (file.readInt() != 0x41434930) return "";   // "ACI0"
            file.seek(aci0 + 0x10);
            return String.format("%016X", Long.reverseBytes(file.readLong()));
        } catch (IOException e) {
            return "";
        }
    }

    public static boolean supported(String id) {
        return US.equals(id) || ASIA.equals(id);
    }

    public static String of(File data) {
        return read(new File(data, "exefs/main.npdm"));
    }
}
