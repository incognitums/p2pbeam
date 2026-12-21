fn main() {
    println!("cargo:rerun-if-changed=assets/p2pbeam.ico");
    #[cfg(windows)]
    {
        if std::env::var_os("CARGO_CFG_WINDOWS").is_some() {
            let mut res = winresource::WindowsResource::new();
            res.set_icon("assets/p2pbeam.ico");
            res.set("ProductName", "p2pbeam Console");
            res.set("FileDescription", "p2pbeam Native Desktop Console");
            res.set("CompanyName", "incognitums");
            res.compile().expect("Failed to compile Windows icon/version resource");
        }
    }
}
