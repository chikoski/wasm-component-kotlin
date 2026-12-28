//! WIT component wrapper for `wasm2kt-decomposer`.
//!
//! Only activates `wit_bindgen::generate!` on `wasm32` targets so `cargo clippy --workspace`
//! and `cargo test --workspace` continue to work on native host platforms.

#[cfg(target_arch = "wasm32")]
mod guest {
    wit_bindgen::generate!({
        path: "../wit",
        world: "decomposer",
    });

    struct DecomposerComponent;

    impl Guest for DecomposerComponent {
        fn decompose(component: Vec<u8>) -> Result<Decomposed, String> {
            let out = wasm2kt_decomposer::decompose_component(&component)
                .map_err(|e| format!("{e:#}"))?;
            Ok(Decomposed {
                plan_json: out.plan_json,
                wit_json: out.wit_json,
                wit_error: out.wit_error,
                modules: out
                    .modules
                    .into_iter()
                    .map(|(name, bytes)| CoreModule { name, bytes })
                    .collect(),
            })
        }

        fn parse_wit_file(file: WitFile) -> Result<String, String> {
            let input = wasm2kt_decomposer::WitFile {
                path: file.path,
                contents: file.contents,
            };
            wasm2kt_decomposer::parse_wit_file_to_json(&input).map_err(|e| format!("{e:#}"))
        }

        fn parse_wit_dir(files: Vec<WitFile>) -> Result<String, String> {
            let inputs: Vec<wasm2kt_decomposer::WitFile> = files
                .into_iter()
                .map(|f| wasm2kt_decomposer::WitFile {
                    path: f.path,
                    contents: f.contents,
                })
                .collect();
            wasm2kt_decomposer::parse_wit_dir_to_json(&inputs).map_err(|e| format!("{e:#}"))
        }
    }

    export!(DecomposerComponent);
}
