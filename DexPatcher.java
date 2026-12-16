import com.android.tools.smali.baksmali.Baksmali;
import com.android.tools.smali.baksmali.BaksmaliOptions;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.MultiDexContainer;
import com.android.tools.smali.dexlib2.writer.io.FileDataStore;
import com.android.tools.smali.dexlib2.writer.pool.DexPool;
import com.android.tools.smali.smali.Smali;
import com.android.tools.smali.smali.SmaliOptions;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public class DexPatcher {

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: DexPatcher <extract-smali|compile-smali|merge-dex> ...");
            System.exit(1);
        }
        String cmd = args[0];
        if ("extract-smali".equals(cmd)) {
            extractSmali(new File(args[1]), args[2], new File(args[3]));
        } else if ("compile-smali".equals(cmd)) {
            compileSmali(new File(args[1]), new File(args[2]));
        } else if ("merge-dex".equals(cmd)) {
            List<File> patchDexes = new ArrayList<>();
            for (int i = 3; i < args.length; i++) {
                patchDexes.add(new File(args[i]));
            }
            mergeDex(new File(args[1]), new File(args[2]), patchDexes);
        } else {
            System.err.println("Unknown command: " + cmd);
            System.exit(1);
        }
    }

    private static void extractSmali(File apkFile, String classDescriptor, File outDir) throws IOException {
        outDir.mkdirs();
        Opcodes opcodes = Opcodes.getDefault();
        MultiDexContainer<? extends DexBackedDexFile> container = DexFileFactory.loadDexContainer(apkFile, opcodes);
        String innerPrefix = classDescriptor.endsWith(";")
                ? classDescriptor.substring(0, classDescriptor.length() - 1) + "$"
                : classDescriptor + "$";
        int extracted = 0;

        for (String dexName : container.getDexEntryNames()) {
            MultiDexContainer.DexEntry<? extends DexBackedDexFile> entry = container.getEntry(dexName);
            if (entry == null) continue;
            DexBackedDexFile dex = entry.getDexFile();
            List<String> matched = new ArrayList<>();
            for (ClassDef cd : dex.getClasses()) {
                String t = cd.getType();
                if (t.equals(classDescriptor) || t.startsWith(innerPrefix)) {
                    matched.add(t);
                }
            }
            if (!matched.isEmpty()) {
                BaksmaliOptions opts = new BaksmaliOptions();
                opts.apiLevel = dex.getOpcodes().api;
                if (!Baksmali.disassembleDexFile(dex, outDir, 2, opts, matched)) {
                    throw new IOException("Baksmali failed for " + classDescriptor);
                }
                extracted += matched.size();
            }
        }
        if (extracted == 0) {
            throw new IOException("Класс " + classDescriptor + " не найден в DEX файлах " + apkFile.getName());
        }
        System.out.println("EXTRACTED_CLASSES=" + extracted);
    }

    private static void compileSmali(File smaliDir, File outDex) throws IOException {
        SmaliOptions opts = new SmaliOptions();
        opts.outputDexFile = outDex.getAbsolutePath();
        opts.apiLevel = 26;
        opts.jobs = 2;
        if (!Smali.assemble(opts, smaliDir.getAbsolutePath())) {
            throw new IOException("Ошибка компиляции Smali (проверьте синтаксис .smali)");
        }
        System.out.println("COMPILED_DEX=" + outDex.getAbsolutePath());
    }

    private static void mergeDex(File origApk, File outApk, List<File> patchDexFiles) throws IOException {
        Opcodes defaultOpcodes = Opcodes.getDefault();
        Map<String, ClassDef> patchClasses = new HashMap<>();
        for (File pf : patchDexFiles) {
            if (!pf.isFile()) continue;
            DexBackedDexFile pDex = DexFileFactory.loadDexFile(pf, defaultOpcodes);
            for (ClassDef cd : pDex.getClasses()) {
                patchClasses.put(cd.getType(), cd);
            }
        }
        System.out.println("PATCH_CLASSES=" + patchClasses.size());

        Map<String, byte[]> replacedDexEntries = new HashMap<>();
        Set<String> appliedDescriptors = new HashSet<>();

        if (!patchClasses.isEmpty()) {
            MultiDexContainer<? extends DexBackedDexFile> container = DexFileFactory.loadDexContainer(origApk, defaultOpcodes);
            List<String> dexNames = new ArrayList<>(container.getDexEntryNames());
            String lastDexName = dexNames.isEmpty() ? "classes.dex" : dexNames.get(dexNames.size() - 1);

            for (String dexName : dexNames) {
                MultiDexContainer.DexEntry<? extends DexBackedDexFile> entry = container.getEntry(dexName);
                if (entry == null) continue;
                DexBackedDexFile dex = entry.getDexFile();

                boolean hasMatch = false;
                for (ClassDef cd : dex.getClasses()) {
                    if (patchClasses.containsKey(cd.getType())) {
                        hasMatch = true;
                        break;
                    }
                }
                if (!hasMatch) continue;

                DexPool pool = new DexPool(dex.getOpcodes());
                for (ClassDef cd : dex.getClasses()) {
                    ClassDef repl = patchClasses.get(cd.getType());
                    if (repl != null) {
                        pool.internClass(repl);
                        appliedDescriptors.add(cd.getType());
                    } else {
                        pool.internClass(cd);
                    }
                }
                File tmpDex = File.createTempFile("patched_", ".dex");
                try {
                    pool.writeTo(new FileDataStore(tmpDex));
                    replacedDexEntries.put(dexName, readAll(tmpDex));
                } finally {
                    tmpDex.delete();
                }
                System.out.println("PATCHED_DEX_ENTRY=" + dexName);
            }

            // Any brand-new classes not found in existing DEX entries go into a new classesN.dex
            List<ClassDef> remaining = new ArrayList<>();
            for (Map.Entry<String, ClassDef> e : patchClasses.entrySet()) {
                if (!appliedDescriptors.contains(e.getKey())) {
                    remaining.add(e.getValue());
                }
            }
            if (!remaining.isEmpty()) {
                int nextIdx = dexNames.size() + 1;
                String newDexName = "classes" + nextIdx + ".dex";
                while (dexNames.contains(newDexName)) {
                    nextIdx++;
                    newDexName = "classes" + nextIdx + ".dex";
                }
                DexPool pool = new DexPool(Opcodes.forApi(26));
                for (ClassDef cd : remaining) {
                    pool.internClass(cd);
                }
                File tmpDex = File.createTempFile("extra_", ".dex");
                try {
                    pool.writeTo(new FileDataStore(tmpDex));
                    replacedDexEntries.put(newDexName, readAll(tmpDex));
                } finally {
                    tmpDex.delete();
                }
                System.out.println("ADDED_DEX_ENTRY=" + newDexName + " (" + remaining.size() + " classes)");
            }
        }

        // Rebuild APK ZIP without old META-INF signatures
        Set<String> written = new HashSet<>();
        try (ZipFile zf = new ZipFile(origApk);
             ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(outApk)))) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            byte[] buf = new byte[32768];
            while (en.hasMoreElements()) {
                ZipEntry ze = en.nextElement();
                String name = ze.getName();
                if (isSignatureEntry(name)) continue;

                byte[] replBytes = replacedDexEntries.get(name);
                if (replBytes != null) {
                    ZipEntry outEntry = new ZipEntry(name);
                    outEntry.setMethod(ZipEntry.DEFLATED);
                    zos.putNextEntry(outEntry);
                    zos.write(replBytes);
                    zos.closeEntry();
                    written.add(name);
                    continue;
                }

                if (ze.getMethod() == ZipEntry.STORED) {
                    // Keep STORED entries uncompressed (critical for resources.arsc & native .so libs on Android!)
                    byte[] raw = readStream(zf.getInputStream(ze));
                    ZipEntry outEntry = new ZipEntry(name);
                    outEntry.setMethod(ZipEntry.STORED);
                    outEntry.setSize(raw.length);
                    outEntry.setCompressedSize(raw.length);
                    CRC32 crc = new CRC32();
                    crc.update(raw);
                    outEntry.setCrc(crc.getValue());
                    zos.putNextEntry(outEntry);
                    zos.write(raw);
                    zos.closeEntry();
                } else {
                    ZipEntry outEntry = new ZipEntry(name);
                    outEntry.setMethod(ZipEntry.DEFLATED);
                    zos.putNextEntry(outEntry);
                    try (InputStream is = zf.getInputStream(ze)) {
                        int n;
                        while ((n = is.read(buf)) > 0) zos.write(buf, 0, n);
                    }
                    zos.closeEntry();
                }
                written.add(name);
            }

            // Write any brand-new classesN.dex entries
            for (Map.Entry<String, byte[]> e : replacedDexEntries.entrySet()) {
                if (!written.contains(e.getKey())) {
                    ZipEntry outEntry = new ZipEntry(e.getKey());
                    outEntry.setMethod(ZipEntry.DEFLATED);
                    zos.putNextEntry(outEntry);
                    zos.write(e.getValue());
                    zos.closeEntry();
                }
            }
        }
        System.out.println("MERGED_APK=" + outApk.getAbsolutePath());
    }

    private static boolean isSignatureEntry(String name) {
        if (!name.startsWith("META-INF/")) return false;
        String upper = name.toUpperCase();
        return upper.equals("META-INF/MANIFEST.MF")
                || upper.endsWith(".SF")
                || upper.endsWith(".RSA")
                || upper.endsWith(".DSA")
                || upper.endsWith(".EC");
    }

    private static byte[] readAll(File f) throws IOException {
        try (FileInputStream fis = new FileInputStream(f)) {
            return readStream(fis);
        }
    }

    private static byte[] readStream(InputStream is) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        byte[] buf = new byte[32768];
        int n;
        while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
        return baos.toByteArray();
    }
}
