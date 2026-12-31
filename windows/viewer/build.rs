//! Puts the Cloud Gallery logo and the program's name into the .exe, so Explorer, the taskbar and
//! the Alt+Tab list show them (the window itself gets the logo in `main.rs`).

fn main() {
    println!("cargo:rerun-if-changed=assets/cloudgallery.ico");
    println!("cargo:rerun-if-changed=build.rs");
    #[cfg(windows)]
    {
        let mut resource = winresource::WindowsResource::new();
        resource
            .set_icon("assets/cloudgallery.ico")
            .set("ProductName", "Cloud Gallery for Windows")
            .set("FileDescription", "Cloud Gallery for Windows");
        if let Err(error) = resource.compile() {
            // A build without the Windows SDK's resource compiler still works; it only lacks the logo.
            println!("cargo:warning=could not add the logo to the program: {error}");
        }
    }
}
