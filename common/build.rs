use std::path::PathBuf;
use std::process::Command;

fn main() {
    println!("cargo:rerun-if-changed=icon.ico");
    println!("cargo:rerun-if-changed=icon.rc");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("windows") {
        let manifest = PathBuf::from(
            std::env::var_os("CARGO_MANIFEST_DIR").expect("CARGO_MANIFEST_DIR is not set"),
        );
        let resource = PathBuf::from(std::env::var_os("OUT_DIR").expect("OUT_DIR is not set"))
            .join("dyak-icon.res");
        let compiler = std::env::var_os("RC").unwrap_or_else(|| "llvm-rc".into());
        let status = Command::new(&compiler)
            .current_dir(&manifest)
            .arg("/FO")
            .arg(&resource)
            .arg("icon.rc")
            .status()
            .unwrap_or_else(|error| panic!("could not start {:?}: {error}", compiler));
        assert!(status.success(), "resource compiler failed with {status}");
        println!("cargo:rustc-link-arg={}", resource.display());
    }
}
