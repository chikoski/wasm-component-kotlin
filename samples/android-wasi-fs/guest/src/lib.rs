wit_bindgen::generate!({
    world: "example:wasi-fs-probe/wasi-fs-probe@0.1.0",
    path: ["../../../runtime-wasi/wit", "wit"],
    generate_all,
});

use exports::example::wasi_fs_probe::probe::{
    CheckCategory, CheckOutcome, CheckResult, DirEntryInfo, EntryStatInfo, Guest, MountCapability,
    MountInfo, MountSuiteReport,
};
use wasi::filesystem::{
    preopens,
    types::{Descriptor, DescriptorFlags, DescriptorType, ErrorCode, OpenFlags, PathFlags},
};
use wit_bindgen::spawn_local;

struct Component;

fn find_mount<'a>(
    dirs: &'a [(Descriptor, String)],
    guest_path: &str,
) -> Result<&'a Descriptor, ErrorCode> {
    dirs.iter()
        .find(|(_, path)| path == guest_path)
        .map(|(desc, _)| desc)
        .ok_or(ErrorCode::NoEntry)
}

async fn collect_directory(dir: &Descriptor) -> Result<Vec<DirEntryInfo>, ErrorCode> {
    let (stream, done) = dir.read_directory();
    let entries = stream.collect().await;
    done.await?;
    Ok(entries
        .into_iter()
        .map(|entry| DirEntryInfo {
            name: entry.name,
            entry_type: entry.type_,
        })
        .collect())
}

async fn read_all_at(file: &Descriptor, offset: u64) -> Result<Vec<u8>, ErrorCode> {
    let (stream, done) = file.read_via_stream(offset);
    let bytes = stream.collect().await;
    done.await?;
    Ok(bytes)
}

async fn write_chunked(file: &Descriptor, offset: u64, chunks: Vec<Vec<u8>>) -> Result<(), ErrorCode> {
    let (mut tx, rx) = wit_stream::new::<u8>();
    spawn_local(async move {
        for chunk in chunks {
            let rem = tx.write_all(chunk).await;
            if !rem.is_empty() {
                break;
            }
        }
    });
    file.write_via_stream(rx, offset).await
}

async fn append_chunked(file: &Descriptor, chunks: Vec<Vec<u8>>) -> Result<(), ErrorCode> {
    let (mut tx, rx) = wit_stream::new::<u8>();
    spawn_local(async move {
        for chunk in chunks {
            let rem = tx.write_all(chunk).await;
            if !rem.is_empty() {
                break;
            }
        }
    });
    file.append_via_stream(rx).await
}

fn check_ok(
    id: &str,
    category: CheckCategory,
    title: &str,
    detail: impl Into<String>,
) -> CheckResult {
    CheckResult {
        id: id.to_string(),
        category,
        title: title.to_string(),
        outcome: CheckOutcome::Passed,
        error: None,
        detail: detail.into(),
    }
}

fn check_expected_err(
    id: &str,
    category: CheckCategory,
    title: &str,
    err: ErrorCode,
    detail: impl Into<String>,
) -> CheckResult {
    CheckResult {
        id: id.to_string(),
        category,
        title: title.to_string(),
        outcome: CheckOutcome::ExpectedError,
        error: Some(err),
        detail: detail.into(),
    }
}

fn check_fail(
    id: &str,
    category: CheckCategory,
    title: &str,
    err: Option<ErrorCode>,
    detail: impl Into<String>,
) -> CheckResult {
    CheckResult {
        id: id.to_string(),
        category,
        title: title.to_string(),
        outcome: CheckOutcome::Failed,
        error: err,
        detail: detail.into(),
    }
}

async fn run_sandbox_escape_checks(root: &Descriptor, checks: &mut Vec<CheckResult>) {
    let cases = [
        ("sandbox_parent", "Reject ../ escape", "../escape.txt", vec![ErrorCode::NotPermitted]),
        ("sandbox_leading_slash", "Reject leading /", "/etc/passwd", vec![ErrorCode::NotPermitted]),
        ("sandbox_backslash", "Reject backslash escape", "a\\..\\escape.txt", vec![ErrorCode::NotPermitted]),
        ("sandbox_nul", "Reject NUL byte", "bad\0name", vec![ErrorCode::Invalid, ErrorCode::NotPermitted]),
    ];
    for (id, title, path, expected) in cases {
        match root
            .open_at(PathFlags::empty(), path.to_string(), OpenFlags::empty(), DescriptorFlags::READ)
            .await
        {
            Ok(_) => checks.push(check_fail(
                id,
                CheckCategory::SandboxAndReadonly,
                title,
                None,
                "escape path unexpectedly succeeded",
            )),
            Err(code) => {
                if expected.iter().any(|e| std::mem::discriminant(e) == std::mem::discriminant(&code)) {
                    checks.push(check_expected_err(
                        id,
                        CheckCategory::SandboxAndReadonly,
                        title,
                        code,
                        "rejected as expected",
                    ));
                } else {
                    checks.push(check_fail(
                        id,
                        CheckCategory::SandboxAndReadonly,
                        title,
                        Some(code),
                        "unexpected error code for escape path",
                    ));
                }
            }
        }
    }
}

async fn run_full_read_write_suite(
    root: &Descriptor,
    checks: &mut Vec<CheckResult>,
) {
    // 1. Traversal
    match collect_directory(root).await {
        Ok(entries) => {
            let has_dot = entries.iter().any(|e| e.name == "." || e.name == "..");
            if has_dot {
                checks.push(check_fail(
                    "dir_read",
                    CheckCategory::Traversal,
                    "Read root directory",
                    None,
                    "directory listing contained '.' or '..'",
                ));
            } else {
                checks.push(check_ok(
                    "dir_read",
                    CheckCategory::Traversal,
                    "Read root directory",
                    format!("entries={}", entries.len()),
                ));
            }
        }
        Err(code) => checks.push(check_fail(
            "dir_read",
            CheckCategory::Traversal,
            "Read root directory",
            Some(code),
            "read_directory failed",
        )),
    }

    match root.stat().await {
        Ok(st) if matches!(st.type_, DescriptorType::Directory) => {
            checks.push(check_ok(
                "dir_stat",
                CheckCategory::Traversal,
                "Stat root directory",
                format!("links={}", st.link_count),
            ));
        }
        Ok(_) => checks.push(check_fail(
            "dir_stat",
            CheckCategory::Traversal,
            "Stat root directory",
            None,
            "root stat was not directory",
        )),
        Err(code) => checks.push(check_fail(
            "dir_stat",
            CheckCategory::Traversal,
            "Stat root directory",
            Some(code),
            "root stat failed",
        )),
    }

    let _ = root.unlink_file_at("_probe_sub/renamed.bin".to_string()).await;
    let _ = root.unlink_file_at("_probe_sub/nested.txt".to_string()).await;
    let _ = root.remove_directory_at("_probe_sub".to_string()).await;
    let _ = root.unlink_file_at("_probe_io.bin".to_string()).await;
    let _ = root.unlink_file_at("_probe_mut.bin".to_string()).await;
    let _ = root.unlink_file_at("_probe_link.bin".to_string()).await;

    match root.create_directory_at("_probe_sub".to_string()).await {
        Ok(()) => {
            let nested = root
                .open_at(
                    PathFlags::empty(),
                    "_probe_sub/nested.txt".to_string(),
                    OpenFlags::CREATE | OpenFlags::TRUNCATE,
                    DescriptorFlags::READ | DescriptorFlags::WRITE,
                )
                .await;
            match nested {
                Ok(f) => {
                    let _ = write_chunked(&f, 0, vec![b"nested".to_vec()]).await;
                    drop(f);
                    match root
                        .open_at(
                            PathFlags::empty(),
                            "_probe_sub".to_string(),
                            OpenFlags::DIRECTORY,
                            DescriptorFlags::READ,
                        )
                        .await
                    {
                        Ok(sub) => match collect_directory(&sub).await {
                            Ok(entries) if entries.iter().any(|e| e.name == "nested.txt") => {
                                checks.push(check_ok(
                                    "subdir_walk",
                                    CheckCategory::Traversal,
                                    "Create and walk subdirectory",
                                    "nested.txt visible in _probe_sub",
                                ));
                            }
                            Ok(_) => checks.push(check_fail(
                                "subdir_walk",
                                CheckCategory::Traversal,
                                "Create and walk subdirectory",
                                None,
                                "nested.txt missing from subdirectory listing",
                            )),
                            Err(code) => checks.push(check_fail(
                                "subdir_walk",
                                CheckCategory::Traversal,
                                "Create and walk subdirectory",
                                Some(code),
                                "failed to read _probe_sub",
                            )),
                        },
                        Err(code) => checks.push(check_fail(
                            "subdir_walk",
                            CheckCategory::Traversal,
                            "Create and walk subdirectory",
                            Some(code),
                            "failed to open _probe_sub",
                        )),
                    }
                }
                Err(code) => checks.push(check_fail(
                    "subdir_walk",
                    CheckCategory::Traversal,
                    "Create and walk subdirectory",
                    Some(code),
                    "failed to create nested file",
                )),
            }
        }
        Err(code) => checks.push(check_fail(
            "subdir_walk",
            CheckCategory::Traversal,
            "Create and walk subdirectory",
            Some(code),
            "create_directory_at failed",
        )),
    }

    // 2. Stream I/O (split write, random offset write, append, random offset read)
    match root
        .open_at(
            PathFlags::empty(),
            "_probe_io.bin".to_string(),
            OpenFlags::CREATE | OpenFlags::TRUNCATE,
            DescriptorFlags::READ | DescriptorFlags::WRITE,
        )
        .await
    {
        Ok(f) => {
            let split_res = write_chunked(
                &f,
                0,
                vec![b"alpha-".to_vec(), b"beta-".to_vec(), b"gamma".to_vec()],
            )
            .await;
            let offset_res = write_chunked(&f, 6, vec![b"BETA!".to_vec()]).await;
            let append_res = append_chunked(&f, vec![b"-omega".to_vec()]).await;
            let read_off = read_all_at(&f, 6).await;
            let read_full = read_all_at(&f, 0).await;
            drop(f);
            match (split_res, offset_res, append_res, read_off, read_full) {
                (Ok(()), Ok(()), Ok(()), Ok(off_bytes), Ok(full_bytes))
                    if off_bytes == b"BETA!gamma-omega" && full_bytes == b"alpha-BETA!gamma-omega" =>
                {
                    checks.push(check_ok(
                        "stream_rw",
                        CheckCategory::StreamIo,
                        "Chunked write, random offset R/W, and append",
                        format!("bytes={}", full_bytes.len()),
                    ));
                }
                (r1, r2, r3, r4, r5) => {
                    let err = r1
                        .err()
                        .or_else(|| r2.err())
                        .or_else(|| r3.err())
                        .or_else(|| r4.as_ref().err().cloned())
                        .or_else(|| r5.as_ref().err().cloned());
                    checks.push(check_fail(
                        "stream_rw",
                        CheckCategory::StreamIo,
                        "Chunked write, random offset R/W, and append",
                        err,
                        "unexpected stream read/write payload",
                    ));
                }
            }
        }
        Err(code) => checks.push(check_fail(
            "stream_rw",
            CheckCategory::StreamIo,
            "Chunked write, random offset R/W, and append",
            Some(code),
            "failed to open _probe_io.bin",
        )),
    }

    // 3. Mutation (set-size, link-at probe, rename-at, unlink-file-at, remove-directory-at)
    match root
        .open_at(
            PathFlags::empty(),
            "_probe_mut.bin".to_string(),
            OpenFlags::CREATE | OpenFlags::TRUNCATE,
            DescriptorFlags::READ | DescriptorFlags::WRITE,
        )
        .await
    {
        Ok(f) => {
            let wr = write_chunked(&f, 0, vec![b"0123456789".to_vec()]).await;
            let shrink = f.set_size(4).await;
            let extend = f.set_size(8).await;
            let content = read_all_at(&f, 0).await;
            drop(f);
            match (wr, shrink, extend, content) {
                (Ok(()), Ok(()), Ok(()), Ok(bytes)) if bytes == b"0123\0\0\0\0" => {
                    checks.push(check_ok(
                        "set_size",
                        CheckCategory::Mutation,
                        "Truncate and zero-extend via set-size",
                        "size 10 -> 4 -> 8",
                    ));
                }
                (r1, r2, r3, r4) => {
                    let err = r1.err().or(r2.err()).or(r3.err()).or(r4.err());
                    checks.push(check_fail(
                        "set_size",
                        CheckCategory::Mutation,
                        "Truncate and zero-extend via set-size",
                        err,
                        "set-size produced unexpected content",
                    ));
                }
            }
        }
        Err(code) => checks.push(check_fail(
            "set_size",
            CheckCategory::Mutation,
            "Truncate and zero-extend via set-size",
            Some(code),
            "failed to open _probe_mut.bin",
        )),
    }

    // Hard link probe: Android SELinux / FUSE / exFAT may reject hard links with NotPermitted/Access/Unsupported.
    match root
        .link_at(
            PathFlags::empty(),
            "_probe_mut.bin".to_string(),
            root,
            "_probe_link.bin".to_string(),
        )
        .await
    {
        Ok(()) => {
            let _ = root.unlink_file_at("_probe_link.bin".to_string()).await;
            checks.push(check_ok(
                "link_at",
                CheckCategory::Mutation,
                "Hard link probe",
                "link_at supported",
            ));
        }
        Err(code @ (ErrorCode::Unsupported | ErrorCode::NotPermitted | ErrorCode::Access)) => {
            checks.push(check_expected_err(
                "link_at",
                CheckCategory::Mutation,
                "Hard link probe",
                code,
                "hard link rejected by underlying filesystem/policy",
            ));
        }
        Err(code) => checks.push(check_fail(
            "link_at",
            CheckCategory::Mutation,
            "Hard link probe",
            Some(code),
            "unexpected link_at failure",
        )),
    }

    let rename_res = root
        .rename_at(
            "_probe_mut.bin".to_string(),
            root,
            "_probe_sub/renamed.bin".to_string(),
        )
        .await;
    let unlink1 = root.unlink_file_at("_probe_sub/renamed.bin".to_string()).await;
    let unlink2 = root.unlink_file_at("_probe_sub/nested.txt".to_string()).await;
    let unlink3 = root.unlink_file_at("_probe_io.bin".to_string()).await;
    let rmdir = root.remove_directory_at("_probe_sub".to_string()).await;
    match (rename_res, unlink1, unlink2, unlink3, rmdir) {
        (Ok(()), Ok(()), Ok(()), Ok(()), Ok(())) => checks.push(check_ok(
            "rename_unlink_rmdir",
            CheckCategory::Mutation,
            "Rename, unlink, and remove directory",
            "all cleanup operations succeeded",
        )),
        (r1, r2, r3, r4, r5) => {
            let err = r1.err().or(r2.err()).or(r3.err()).or(r4.err()).or(r5.err());
            checks.push(check_fail(
                "rename_unlink_rmdir",
                CheckCategory::Mutation,
                "Rename, unlink, and remove directory",
                err,
                "mutation cleanup failed",
            ));
        }
    }

    // 4. Sandbox and read-only handle check
    run_sandbox_escape_checks(root, checks).await;
    match root
        .open_at(
            PathFlags::empty(),
            "_probe_ro_handle.txt".to_string(),
            OpenFlags::CREATE | OpenFlags::TRUNCATE,
            DescriptorFlags::READ,
        )
        .await
    {
        Ok(ro_handle) => {
            let write_res = write_chunked(&ro_handle, 0, vec![b"nope".to_vec()]).await;
            drop(ro_handle);
            let _ = root.unlink_file_at("_probe_ro_handle.txt".to_string()).await;
            match write_res {
                Err(code @ (ErrorCode::BadDescriptor | ErrorCode::ReadOnly)) => {
                    checks.push(check_expected_err(
                        "ro_handle_write",
                        CheckCategory::SandboxAndReadonly,
                        "Reject write on read-only file descriptor",
                        code,
                        "write rejected as expected",
                    ));
                }
                Ok(()) => checks.push(check_fail(
                    "ro_handle_write",
                    CheckCategory::SandboxAndReadonly,
                    "Reject write on read-only file descriptor",
                    None,
                    "write unexpectedly succeeded on read-only descriptor",
                )),
                Err(code) => checks.push(check_fail(
                    "ro_handle_write",
                    CheckCategory::SandboxAndReadonly,
                    "Reject write on read-only file descriptor",
                    Some(code),
                    "unexpected error on read-only descriptor write",
                )),
            }
        }
        Err(code) => checks.push(check_fail(
            "ro_handle_write",
            CheckCategory::SandboxAndReadonly,
            "Reject write on read-only file descriptor",
            Some(code),
            "failed to open file with READ flag",
        )),
    }
}

async fn run_read_only_suite(
    root: &Descriptor,
    probe_file: Option<&str>,
    checks: &mut Vec<CheckResult>,
) {
    match collect_directory(root).await {
        Ok(entries) => checks.push(check_ok(
            "dir_read",
            CheckCategory::Traversal,
            "Read root directory",
            format!("entries={}", entries.len()),
        )),
        Err(code) => checks.push(check_fail(
            "dir_read",
            CheckCategory::Traversal,
            "Read root directory",
            Some(code),
            "read_directory failed",
        )),
    }

    match root.stat().await {
        Ok(st) if matches!(st.type_, DescriptorType::Directory) => checks.push(check_ok(
            "dir_stat",
            CheckCategory::Traversal,
            "Stat root directory",
            format!("links={}", st.link_count),
        )),
        Ok(_) => checks.push(check_fail(
            "dir_stat",
            CheckCategory::Traversal,
            "Stat root directory",
            None,
            "root stat was not directory",
        )),
        Err(code) => checks.push(check_fail(
            "dir_stat",
            CheckCategory::Traversal,
            "Stat root directory",
            Some(code),
            "root stat failed",
        )),
    }

    if let Some(file_name) = probe_file {
        match root
            .open_at(
                PathFlags::empty(),
                file_name.to_string(),
                OpenFlags::empty(),
                DescriptorFlags::READ,
            )
            .await
        {
            Ok(file) => {
                match read_all_at(&file, 0).await {
                    Ok(bytes) => checks.push(check_ok(
                        "stream_read_zero",
                        CheckCategory::StreamIo,
                        "Read probe file from offset 0",
                        format!("bytes={}", bytes.len()),
                    )),
                    Err(code) => checks.push(check_fail(
                        "stream_read_zero",
                        CheckCategory::StreamIo,
                        "Read probe file from offset 0",
                        Some(code),
                        "read_via_stream(0) failed",
                    )),
                }
                match read_all_at(&file, 4).await {
                    Ok(bytes) => checks.push(check_ok(
                        "stream_read_offset",
                        CheckCategory::StreamIo,
                        "Read probe file from offset 4",
                        format!("bytes={}", bytes.len()),
                    )),
                    Err(code @ ErrorCode::InvalidSeek) => checks.push(check_expected_err(
                        "stream_read_offset",
                        CheckCategory::StreamIo,
                        "Read probe file from offset 4",
                        code,
                        "non-seekable stream returned invalid-seek",
                    )),
                    Err(code) => checks.push(check_fail(
                        "stream_read_offset",
                        CheckCategory::StreamIo,
                        "Read probe file from offset 4",
                        Some(code),
                        "unexpected offset read error",
                    )),
                }
                match write_chunked(&file, 0, vec![b"ro".to_vec()]).await {
                    Err(code @ (ErrorCode::ReadOnly | ErrorCode::BadDescriptor)) => {
                        checks.push(check_expected_err(
                            "ro_file_write",
                            CheckCategory::SandboxAndReadonly,
                            "Reject write on read-only open file",
                            code,
                            "write rejected as expected",
                        ));
                    }
                    Ok(()) => checks.push(check_fail(
                        "ro_file_write",
                        CheckCategory::SandboxAndReadonly,
                        "Reject write on read-only open file",
                        None,
                        "write unexpectedly succeeded",
                    )),
                    Err(code) => checks.push(check_fail(
                        "ro_file_write",
                        CheckCategory::SandboxAndReadonly,
                        "Reject write on read-only open file",
                        Some(code),
                        "unexpected error on read-only write",
                    )),
                }
            }
            Err(code) => checks.push(check_fail(
                "stream_read_zero",
                CheckCategory::StreamIo,
                "Open probe file",
                Some(code),
                "open_at failed",
            )),
        }
    }

    match root.create_directory_at("_ro_mkdir".to_string()).await {
        Err(code @ ErrorCode::ReadOnly) => checks.push(check_expected_err(
            "ro_mkdir",
            CheckCategory::Mutation,
            "Reject create_directory_at on read-only mount",
            code,
            "rejected with read-only",
        )),
        Ok(()) => checks.push(check_fail(
            "ro_mkdir",
            CheckCategory::Mutation,
            "Reject create_directory_at on read-only mount",
            None,
            "create_directory_at unexpectedly succeeded",
        )),
        Err(code) => checks.push(check_fail(
            "ro_mkdir",
            CheckCategory::Mutation,
            "Reject create_directory_at on read-only mount",
            Some(code),
            "expected read-only",
        )),
    }

    match root
        .open_at(
            PathFlags::empty(),
            "_ro_create.txt".to_string(),
            OpenFlags::CREATE,
            DescriptorFlags::WRITE,
        )
        .await
    {
        Err(code @ ErrorCode::ReadOnly) => checks.push(check_expected_err(
            "ro_open_create",
            CheckCategory::Mutation,
            "Reject open_at(CREATE) on read-only mount",
            code,
            "rejected with read-only",
        )),
        Ok(_) => checks.push(check_fail(
            "ro_open_create",
            CheckCategory::Mutation,
            "Reject open_at(CREATE) on read-only mount",
            None,
            "open_at(CREATE) unexpectedly succeeded",
        )),
        Err(code) => checks.push(check_fail(
            "ro_open_create",
            CheckCategory::Mutation,
            "Reject open_at(CREATE) on read-only mount",
            Some(code),
            "expected read-only",
        )),
    }

    run_sandbox_escape_checks(root, checks).await;
}

async fn run_virtual_writable_suite(
    root: &Descriptor,
    probe_file: Option<&str>,
    checks: &mut Vec<CheckResult>,
) {
    match collect_directory(root).await {
        Ok(entries) => checks.push(check_ok(
            "dir_read",
            CheckCategory::Traversal,
            "Read virtual directory",
            format!("entries={}", entries.len()),
        )),
        Err(code) => checks.push(check_fail(
            "dir_read",
            CheckCategory::Traversal,
            "Read virtual directory",
            Some(code),
            "read_directory failed",
        )),
    }

    if let Some(target) = probe_file {
        match root
            .open_at(
                PathFlags::empty(),
                target.to_string(),
                OpenFlags::CREATE | OpenFlags::TRUNCATE,
                DescriptorFlags::READ | DescriptorFlags::WRITE,
            )
            .await
        {
            Ok(file) => {
                let wr = write_chunked(&file, 0, vec![b"virtual-".to_vec(), b"probe!".to_vec()]).await;
                let sync = file.sync_data().await;
                drop(file);
                let rd = match root
                    .open_at(
                        PathFlags::empty(),
                        target.to_string(),
                        OpenFlags::empty(),
                        DescriptorFlags::READ,
                    )
                    .await
                {
                    Ok(rf) => {
                        let data = read_all_at(&rf, 0).await;
                        drop(rf);
                        data
                    }
                    Err(code) => Err(code),
                };
                match (wr, sync, rd) {
                    (Ok(()), Ok(()), Ok(bytes)) if bytes == b"virtual-probe!" => {
                        checks.push(check_ok(
                            "virtual_rw",
                            CheckCategory::StreamIo,
                            "Write, sync, and read back virtual file",
                            format!("bytes={}", bytes.len()),
                        ));
                    }
                    (r1, r2, r3) => {
                        let err = r1.err().or(r2.err()).or(r3.err());
                        checks.push(check_fail(
                            "virtual_rw",
                            CheckCategory::StreamIo,
                            "Write, sync, and read back virtual file",
                            err,
                            "virtual write/read mismatch",
                        ));
                    }
                }
            }
            Err(code) => checks.push(check_fail(
                "virtual_rw",
                CheckCategory::StreamIo,
                "Write, sync, and read back virtual file",
                Some(code),
                "open_at for virtual write failed",
            )),
        }
    }

    match root.create_directory_at("_probe_vdir".to_string()).await {
        Ok(()) => {
            let _ = root.remove_directory_at("_probe_vdir".to_string()).await;
            checks.push(check_ok(
                "virtual_mkdir",
                CheckCategory::Mutation,
                "Directory mutation probe",
                "create_directory_at supported",
            ));
        }
        Err(code @ (ErrorCode::Unsupported | ErrorCode::ReadOnly | ErrorCode::NotPermitted)) => {
            checks.push(check_expected_err(
                "virtual_mkdir",
                CheckCategory::Mutation,
                "Directory mutation probe",
                code,
                "provider rejected directory creation cleanly",
            ));
        }
        Err(code) => checks.push(check_fail(
            "virtual_mkdir",
            CheckCategory::Mutation,
            "Directory mutation probe",
            Some(code),
            "unexpected virtual mkdir error",
        )),
    }

    run_sandbox_escape_checks(root, checks).await;
}

async fn run_denied_suite(
    root: &Descriptor,
    probe_file: Option<&str>,
    checks: &mut Vec<CheckResult>,
) {
    match collect_directory(root).await {
        Err(code @ (ErrorCode::Access | ErrorCode::NotPermitted)) => checks.push(check_expected_err(
            "denied_dir_read",
            CheckCategory::Traversal,
            "Read denied mount directory",
            code,
            "returned normalized error code without trap",
        )),
        Ok(_) => checks.push(check_fail(
            "denied_dir_read",
            CheckCategory::Traversal,
            "Read denied mount directory",
            None,
            "read_directory unexpectedly succeeded on denied mount",
        )),
        Err(code) => checks.push(check_fail(
            "denied_dir_read",
            CheckCategory::Traversal,
            "Read denied mount directory",
            Some(code),
            "unexpected error code on denied mount",
        )),
    }

    if let Some(target) = probe_file {
        match root
            .open_at(
                PathFlags::empty(),
                target.to_string(),
                OpenFlags::empty(),
                DescriptorFlags::READ,
            )
            .await
        {
            Err(code @ (ErrorCode::Access | ErrorCode::NotPermitted)) => {
                checks.push(check_expected_err(
                    "denied_open",
                    CheckCategory::StreamIo,
                    "Open on denied mount",
                    code,
                    "returned normalized error code without trap",
                ));
            }
            Ok(_) => checks.push(check_fail(
                "denied_open",
                CheckCategory::StreamIo,
                "Open on denied mount",
                None,
                "open_at unexpectedly succeeded on denied mount",
            )),
            Err(code) => checks.push(check_fail(
                "denied_open",
                CheckCategory::StreamIo,
                "Open on denied mount",
                Some(code),
                "unexpected error on denied open_at",
            )),
        }
    } else {
        match root.stat().await {
            Err(code @ (ErrorCode::Access | ErrorCode::NotPermitted)) => {
                checks.push(check_expected_err(
                    "denied_stat",
                    CheckCategory::StreamIo,
                    "Stat denied mount",
                    code,
                    "returned normalized error code without trap",
                ));
            }
            Ok(_) => checks.push(check_fail(
                "denied_stat",
                CheckCategory::StreamIo,
                "Stat denied mount",
                None,
                "stat unexpectedly succeeded on denied mount",
            )),
            Err(code) => checks.push(check_fail(
                "denied_stat",
                CheckCategory::StreamIo,
                "Stat denied mount",
                Some(code),
                "unexpected error on denied stat",
            )),
        }
    }

    match root.create_directory_at("_denied".to_string()).await {
        Err(
            code @ (ErrorCode::Access
            | ErrorCode::NotPermitted
            | ErrorCode::ReadOnly
            | ErrorCode::Unsupported),
        ) => {
            checks.push(check_expected_err(
                "denied_mkdir",
                CheckCategory::Mutation,
                "Mutate denied mount",
                code,
                "returned normalized error code",
            ));
        }
        Ok(_) => checks.push(check_fail(
            "denied_mkdir",
            CheckCategory::Mutation,
            "Mutate denied mount",
            None,
            "create_directory_at unexpectedly succeeded",
        )),
        Err(code) => checks.push(check_fail(
            "denied_mkdir",
            CheckCategory::Mutation,
            "Mutate denied mount",
            Some(code),
            "unexpected error on denied mkdir",
        )),
    }

    run_sandbox_escape_checks(root, checks).await;
}

impl Guest for Component {
    async fn list_mounts() -> Vec<MountInfo> {
        let dirs = preopens::get_directories();
        let mut out = Vec::with_capacity(dirs.len());
        for (desc, guest_path) in dirs {
            match collect_directory(&desc).await {
                Ok(entries) => out.push(MountInfo {
                    guest_path,
                    entry_count: entries.len() as u32,
                    error: None,
                }),
                Err(code) => out.push(MountInfo {
                    guest_path,
                    entry_count: 0,
                    error: Some(code),
                }),
            }
        }
        out
    }

    async fn list_entries(guest_path: String, subpath: String) -> Result<Vec<DirEntryInfo>, ErrorCode> {
        let dirs = preopens::get_directories();
        let root = find_mount(&dirs, &guest_path)?;
        if subpath.is_empty() || subpath == "." {
            collect_directory(root).await
        } else {
            let sub = root
                .open_at(
                    PathFlags::empty(),
                    subpath,
                    OpenFlags::DIRECTORY,
                    DescriptorFlags::READ,
                )
                .await?;
            collect_directory(&sub).await
        }
    }

    async fn stat_entry(guest_path: String, subpath: String) -> Result<EntryStatInfo, ErrorCode> {
        let dirs = preopens::get_directories();
        let root = find_mount(&dirs, &guest_path)?;
        let st = if subpath.is_empty() || subpath == "." {
            root.stat().await?
        } else {
            root.stat_at(PathFlags::empty(), subpath).await?
        };
        Ok(EntryStatInfo {
            entry_type: st.type_,
            size: st.size,
            link_count: st.link_count,
        })
    }

    async fn read_bytes(
        guest_path: String,
        subpath: String,
        offset: u64,
        max_len: u32,
    ) -> Result<Vec<u8>, ErrorCode> {
        let dirs = preopens::get_directories();
        let root = find_mount(&dirs, &guest_path)?;
        let file = root
            .open_at(
                PathFlags::empty(),
                subpath,
                OpenFlags::empty(),
                DescriptorFlags::READ,
            )
            .await?;
        let mut bytes = read_all_at(&file, offset).await?;
        let limit = max_len as usize;
        if bytes.len() > limit {
            bytes.truncate(limit);
        }
        Ok(bytes)
    }

    async fn write_bytes(
        guest_path: String,
        subpath: String,
        offset: u64,
        data: Vec<u8>,
        create: bool,
        truncate: bool,
    ) -> Result<u64, ErrorCode> {
        let dirs = preopens::get_directories();
        let root = find_mount(&dirs, &guest_path)?;
        let mut open_flags = OpenFlags::empty();
        if create {
            open_flags |= OpenFlags::CREATE;
        }
        if truncate {
            open_flags |= OpenFlags::TRUNCATE;
        }
        let file = root
            .open_at(
                PathFlags::empty(),
                subpath,
                open_flags,
                DescriptorFlags::READ | DescriptorFlags::WRITE,
            )
            .await?;
        let total = data.len() as u64;
        write_chunked(&file, offset, vec![data]).await?;
        file.sync_data().await?;
        Ok(total)
    }

    async fn probe_mount(
        guest_path: String,
        capability: MountCapability,
        probe_file: Option<String>,
    ) -> MountSuiteReport {
        let dirs = preopens::get_directories();
        let mut checks = Vec::new();
        let Ok(root) = find_mount(&dirs, &guest_path) else {
            checks.push(check_fail(
                "mount_lookup",
                CheckCategory::Traversal,
                "Locate preopened mount",
                Some(ErrorCode::NoEntry),
                format!("mount '{guest_path}' not preopened"),
            ));
            return MountSuiteReport {
                guest_path,
                capability,
                checks,
            };
        };

        match capability {
            MountCapability::FullReadWrite => run_full_read_write_suite(root, &mut checks).await,
            MountCapability::VirtualWritable => {
                run_virtual_writable_suite(root, probe_file.as_deref(), &mut checks).await
            }
            MountCapability::ReadOnly => {
                run_read_only_suite(root, probe_file.as_deref(), &mut checks).await
            }
            MountCapability::DeniedOrRevoked => {
                run_denied_suite(root, probe_file.as_deref(), &mut checks).await
            }
        }

        MountSuiteReport {
            guest_path,
            capability,
            checks,
        }
    }
}

export!(Component);
