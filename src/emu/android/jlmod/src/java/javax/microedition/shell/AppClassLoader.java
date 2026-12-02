/*
 * Copyright 2015-2016 Nickolay Savchenko
 * Copyright 2017-2021 Nikita Shakarun
 * Copyright 2020-2023 Yury Kharchenko
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package javax.microedition.shell;

import android.util.Log;

import net.lingala.zip4j.model.FileHeader;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.Closeable;
import java.io.FileInputStream;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.zip.ZipEntry;

import javax.microedition.lcdui.TextureResources;
import javax.microedition.lcdui.TextureResourcePolicy;

import dalvik.system.DexClassLoader;
import ru.playsoftware.j2meloader.BuildConfig;
import ru.playsoftware.j2meloader.config.Config;
import ru.playsoftware.j2meloader.util.FileUtils;
import ru.playsoftware.j2meloader.util.IOUtils;
import ru.woesss.util.zip.ZipFile;

public class AppClassLoader extends DexClassLoader {
	private static final String TAG = AppClassLoader.class.getName();

	private static AppClassLoader instance;
	private static ZipFile zipFile;
	private static String sDataDir;
	private static File sOldResDir;
	private static volatile StaticResources staticResources;

	AppClassLoader(String paths, String tmpDir, ClassLoader parent, File appDir) {
		super(paths, tmpDir, null, new CoreClassLoader(parent));
		if (appDir == null)
			throw new NullPointerException("App path is null");
		sOldResDir = new File(appDir, Config.MIDLET_RES_DIR);
		instance = this;
		setDataDir(appDir);
		File jar = new File(appDir, Config.MIDLET_RES_FILE);
		zipFile = jar.exists() ? new ZipFile(jar) : null;
		StaticResources resources = !BuildConfig.FULL_EMULATOR
				? StaticResources.forClassLoader(AppClassLoader.class.getClassLoader())
				: jar.exists() ? StaticResources.forArchive(jar) : StaticResources.forDirectory(sOldResDir);
		staticResources = resources;
		TextureResources.onResourcesReady(resources);
	}

	public static void setDataDir(File appDir) {
		sDataDir = appDir.getParentFile().getParent() + Config.MIDLET_DATA_DIR + appDir.getName();
		if (!BuildConfig.FULL_EMULATOR) {
			StaticResources resources = StaticResources.forClassLoader(AppClassLoader.class.getClassLoader());
			staticResources = resources;
			TextureResources.onResourcesReady(resources);
		}
	}

	public static InputStream getResourceAsStream(Class<?> resClass, String resName) {
		Log.d(TAG, "CUSTOM GET RES CALLED WITH PATH: " + resName);
		if (resName == null || resName.equals("")) {
			Log.w(TAG, "Can't load res on empty path");
			return null;
		}
		// Add support for Siemens file path
		String normName = resName.replace('\\', '/');
		// Remove double slashes
		normName = normName.replaceAll("//+", "/");
		if (normName.charAt(0) != '/' && resClass != null && resClass.getPackage() != null) {
			String className = resClass.getPackage().getName().replace('.', '/');
			normName = className + "/" + normName;
		}
		// Remove leading slash
		if (normName.charAt(0) == '/') {
			normName = normName.substring(1);
		}
		byte[] data = getResourceBytes(normName);
		if (data == null) {
			Log.w(TAG, "Can't load res: " + resName);
			return null;
		}
		return new ByteArrayInputStream(data);
	}

	/** A fixed source snapshot: a scanner never consults another MIDlet's global fields. */
	public static final class StaticResources {
		private final File archive;
		private final File directory;
		private final ClassLoader loader;

		private StaticResources(File archive, File directory, ClassLoader loader) {
			this.archive = archive;
			this.directory = directory;
			this.loader = loader;
		}

		public static StaticResources forArchive(File archive) { return new StaticResources(archive, null, null); }
		public static StaticResources forDirectory(File directory) { return new StaticResources(null, directory, null); }
		private static StaticResources forClassLoader(ClassLoader loader) { return new StaticResources(null, null, loader); }
		public ResourceReader open() throws IOException { return new ResourceReader(this); }
	}

	public interface ResourceVisitor {
		void visit(String name, ResourceReader reader) throws IOException;
	}

	/** Uses API-21-compatible java.io traversal and keeps the archive open only for this reader. */
	public static final class ResourceReader implements Closeable {
		private final java.util.zip.ZipFile archive;
		private final File directory;
		private final ClassLoader loader;

		private ResourceReader(StaticResources source) throws IOException {
			archive = source.archive == null ? null : new java.util.zip.ZipFile(source.archive);
			directory = source.directory == null ? null : source.directory.getCanonicalFile();
			loader = source.loader;
		}

		public byte[] read(String rawName, int maxBytes, TextureResourcePolicy.Budget budget) throws IOException {
			String name = TextureResourcePolicy.normalizeName(rawName);
			if (name == null || maxBytes <= 0) return null;
			if (budget != null) budget.check();
			if (archive != null) {
				ZipEntry entry = archive.getEntry(name);
				if (entry == null || entry.isDirectory() || entry.getSize() > maxBytes) return null;
				try (InputStream in = archive.getInputStream(entry)) {
					return TextureResourcePolicy.readBounded(in, maxBytes, budget);
				}
			}
			if (directory != null) {
				File file = new File(directory, name).getCanonicalFile();
				if (!inside(directory, file) || !file.isFile() || file.length() > maxBytes) return null;
				try (InputStream in = new FileInputStream(file)) {
					return TextureResourcePolicy.readBounded(in, maxBytes, budget);
				}
			}
			if (loader == null) return null;
			try (InputStream in = loader.getResourceAsStream(name)) {
				return in == null ? null : TextureResourcePolicy.readBounded(in, maxBytes, budget);
			}
		}

		public void forEach(ResourceVisitor visitor, TextureResourcePolicy.Budget budget) throws IOException {
			if (archive != null) {
				Enumeration<? extends ZipEntry> entries = archive.entries();
				while (entries.hasMoreElements()) {
					budget.entry();
					ZipEntry entry = entries.nextElement();
					if (!entry.isDirectory() && TextureResourcePolicy.normalizeName(entry.getName()) != null)
						visitor.visit(entry.getName(), this);
				}
			} else if (directory != null) {
				collect(directory, visitor, budget, new HashSet<>(), 0);
			}
			// ClassLoader has no portable resource enumeration API; runtime decoding still exports images.
		}

		private void collect(File current, ResourceVisitor visitor, TextureResourcePolicy.Budget budget,
				Set<String> visited, int depth) throws IOException {
			budget.check();
			File canonical = current.getCanonicalFile();
			if (depth > 32 || (!canonical.equals(directory) && !inside(directory, canonical))
					|| !visited.add(canonical.getPath())) return;
			File[] files = canonical.listFiles();
			if (files == null) return;
			Arrays.sort(files);
			for (File file : files) {
				budget.entry();
				try {
					File resolved = file.getCanonicalFile();
					if (!inside(directory, resolved)) continue;
					if (resolved.isDirectory()) collect(resolved, visitor, budget, visited, depth + 1);
					else if (resolved.isFile()) visitor.visit(directory.toURI().relativize(resolved.toURI()).getPath(), this);
				} catch (TextureResourcePolicy.ScanStoppedException e) {
					throw e;
				} catch (IOException e) {
					Log.w(TAG, "Skipping inaccessible static resource " + file, e);
				}
			}
		}

		private static boolean inside(File base, File child) {
			return child.getPath().startsWith(base.getPath() + File.separator);
		}

		@Override public void close() throws IOException { if (archive != null) archive.close(); }
	}

	public static StaticResources snapshotStaticResources() { return staticResources; }

	/** Creates a source snapshot for a configured game without changing the active MIDlet loader. */
	public static StaticResources resourcesForGame(File appDir) {
		if (appDir == null || !appDir.isDirectory()) return null;
		File archive = new File(appDir, Config.MIDLET_RES_FILE);
		if (archive.isFile()) return StaticResources.forArchive(archive);
		File directory = new File(appDir, Config.MIDLET_RES_DIR);
		return directory.isDirectory() ? StaticResources.forDirectory(directory) : null;
	}

	/** Reads a resource only from one snapshot of the active MIDlet's archive/directory. */
	public static byte[] getStaticResourceBytes(String resName, int maxBytes) throws IOException {
		StaticResources source = staticResources;
		if (source == null) return null;
		try (ResourceReader reader = source.open()) { return reader.read(resName, maxBytes, null); }
	}

	public static java.util.List<String> listStaticResourceNames() {
		java.util.ArrayList<String> names = new java.util.ArrayList<>();
		StaticResources source = staticResources;
		if (source == null) return names;
		TextureResourcePolicy.Budget budget = new TextureResourcePolicy.Budget(0, 65536, 4096, 60000, () -> true);
		try (ResourceReader reader = source.open()) { reader.forEach((name, ignored) -> names.add(name), budget); }
		catch (IOException e) { Log.w(TAG, "Static resource enumeration stopped: " + e.getMessage()); }
		return names;
	}

	public static String getDataDir() {
		return sDataDir;
	}

	public static byte[] getResourceAsBytes(String resName) {
		if (resName == null || resName.equals("")) {
			Log.w(TAG, "Can't load res on empty path");
			return null;
		}
		// Add support for Siemens file path
		String normName = resName.replace('\\', '/');
		// Remove double slashes
		normName = normName.replaceAll("//+", "/");
		// Remove leading slash
		if (normName.charAt(0) == '/') {
			normName = normName.substring(1);
		}
		byte[] data = getResourceBytes(normName);
		if (data == null) {
			Log.w(TAG, "Can't load res: " + resName);
			return null;
		}
		return data;
	}

	private static byte[] getResourceBytes(String name) {
		if (name.equals("")) {
			Log.w(TAG, "Can't load res on empty path");
			return null;
		}
		if (!BuildConfig.FULL_EMULATOR) {
			try {
				InputStream stream = AppClassLoader.class.getClassLoader().getResourceAsStream(name);
				if (stream != null) {
					return IOUtils.toByteArray(stream);
				}
				Log.e(TAG, "getResourceBytes: resource not found " + name);
				return null;
			} catch (Exception e) {
				Log.e(TAG, "getResourceBytes: " + name, e);
				return null;
			}
		}
		if (zipFile == null) {
			final File file = new File(sOldResDir, name);
			try {
				return FileUtils.getBytes(file);
			} catch (Exception e) {
				Log.w(TAG, "getResourceBytes: from file=" + file, e);
				return null;
			}
		}
		DataInputStream dis = null;
		try {
			FileHeader header = zipFile.getFileHeader(name);
			if (header == null) {
				return null;
			}
			dis = new DataInputStream(zipFile.getInputStream(header));
			byte[] data = new byte[(int) header.getUncompressedSize()];
			dis.readFully(data);
			return data;
		} catch (Exception e) {
			Log.e(TAG, "getResourceBytes: ", e);
		} finally {
			if (dis != null) {
				try {
					dis.close();
				} catch (IOException e) {
					Log.e(TAG, "getResourceBytes: error close stream", e);
				}
			}
		}
		return null;
	}

	public static AppClassLoader getInstance() {
		return instance;
	}
}
