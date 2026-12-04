"""Check the JARs shipped inside the application against their Maven originals."""
import hashlib
import io
import os
from pathlib import Path
import re
import sys
import zipfile


def original_hash(name, dependencies):
    if name in dependencies:
        with dependencies[name].open("rb") as source:
            return hashlib.file_digest(source, "sha256").digest()
    # Spring Boot injects its jar-mode tool from the Maven plugin's loader library.
    match = re.fullmatch(r"spring-boot-jarmode-tools-(.+)\.jar", name)
    if not match:
        raise ValueError(f"No original Maven artifact found for packaged dependency {name}")
    version = match[1]
    group = dependencies[f"spring-boot-{version}.jar"].parents[2]
    loader = group / "spring-boot-loader-tools" / version / f"spring-boot-loader-tools-{version}.jar"
    with zipfile.ZipFile(loader) as source:
        return hashlib.sha256(source.read("META-INF/jarmode/spring-boot-jarmode-tools.jar")).digest()


def check(application, classpath):
    paths = [Path(entry) for entry in classpath.read_text().strip().split(os.pathsep)]
    dependencies = {path.name: path for path in paths}
    notice_count = 0
    with zipfile.ZipFile(application) as package:
        libraries = sorted(name for name in package.namelist() if re.fullmatch(r"BOOT-INF/lib/[^/]+\.jar", name))
        for library in libraries:
            name = Path(library).name
            data = package.read(library)
            if hashlib.sha256(data).digest() != original_hash(name, dependencies):
                raise ValueError(f"Packaged dependency differs from Maven artifact: {name}")
            with zipfile.ZipFile(io.BytesIO(data)) as dependency:
                for entry in dependency.infolist():
                    if not entry.is_dir() and re.search(r"(?:^|/)(?:licen[cs]e|notice|copyright|copying)(?:$|[._-])",
                                                        entry.filename, re.IGNORECASE):
                        print(f"{name}\t{entry.filename}")
                        notice_count += 1
    if not notice_count:
        raise ValueError("No license or attribution notices found in the packaged dependencies")
    print(f"Verified {len(libraries)} complete packaged runtime JARs against Maven, including {notice_count} notice files.")


if __name__ == "__main__":
    check(Path(sys.argv[1]), Path(sys.argv[2]))
