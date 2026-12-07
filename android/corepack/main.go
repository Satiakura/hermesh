// Command corepack validates and packages the Android owner core for Gradle.
package main

import (
	"archive/zip"
	"bytes"
	"debug/elf"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
)

func main() {
	if len(os.Args) != 3 {
		fmt.Fprintln(os.Stderr, "usage: corepack <libhermeshcore.so> <output.aar>")
		os.Exit(2)
	}
	if err := pack(os.Args[1], os.Args[2]); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
	fmt.Println("Built arm64-v8a core:", os.Args[2])
}

func pack(lib, dest string) error {
	binary, err := elf.Open(lib)
	if err != nil {
		return err
	}
	defer binary.Close()
	if binary.Class != elf.ELFCLASS64 || binary.Machine != elf.EM_AARCH64 || binary.Type != elf.ET_DYN {
		return errors.New("Android core is not an AArch64 shared library")
	}
	for _, p := range binary.Progs {
		if p.Type == elf.PT_LOAD && p.Align < 16384 {
			return errors.New("Android core does not support 16 KiB memory pages")
		}
	}

	if err := os.MkdirAll(filepath.Dir(dest), 0755); err != nil {
		return err
	}
	out, err := os.CreateTemp(filepath.Dir(dest), "hermesh-core-*.aar")
	if err != nil {
		return err
	}
	defer os.Remove(out.Name())
	archive := zip.NewWriter(out)
	write := func(name string, content io.Reader) error {
		entry, err := archive.Create(name)
		if err != nil {
			return err
		}
		_, err = io.Copy(entry, content)
		return err
	}
	fill := func() error {
		const manifest = `<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="ai.hermesh.android.core"><uses-sdk android:minSdkVersion="31" /></manifest>`
		if err := write("AndroidManifest.xml", bytes.NewBufferString(manifest)); err != nil {
			return err
		}
		var emptyJar bytes.Buffer
		if err := zip.NewWriter(&emptyJar).Close(); err != nil {
			return err
		}
		if err := write("classes.jar", &emptyJar); err != nil {
			return err
		}
		f, err := os.Open(lib)
		if err != nil {
			return err
		}
		defer f.Close()
		return write("jni/arm64-v8a/libhermeshcore.so", f)
	}
	if err := errors.Join(fill(), archive.Close(), out.Close()); err != nil {
		return err
	}
	return os.Rename(out.Name(), dest)
}
