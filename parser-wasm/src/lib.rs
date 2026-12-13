use std::alloc::{Layout, alloc as rust_alloc, dealloc as rust_dealloc};
use std::slice;

use deno_task_shell::parser::{SequentialList, parse as parse_shell};
use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
enum ParseResponse {
  Ok(SequentialList),
  Err(String),
}

fn pack_bytes(bytes: &[u8]) -> u64 {
  let len = bytes.len();
  if len == 0 {
    return 0;
  }
  let ptr = alloc(len);
  if ptr.is_null() {
    return 0;
  }
  unsafe {
    std::ptr::copy_nonoverlapping(bytes.as_ptr(), ptr, len);
  }
  ((ptr as u64) << 32) | (len as u64)
}

#[unsafe(no_mangle)]
pub extern "C" fn alloc(len: usize) -> *mut u8 {
  if len == 0 {
    return std::ptr::null_mut();
  }
  let Ok(layout) = Layout::from_size_align(len, 1) else {
    return std::ptr::null_mut();
  };
  unsafe { rust_alloc(layout) }
}

#[unsafe(no_mangle)]
pub extern "C" fn dealloc(ptr: *mut u8, len: usize) {
  if ptr.is_null() || len == 0 {
    return;
  }
  if let Ok(layout) = Layout::from_size_align(len, 1) {
    unsafe { rust_dealloc(ptr, layout) };
  }
}

#[unsafe(no_mangle)]
pub extern "C" fn version() -> u64 {
  pack_bytes(b"deno_task_shell 0.33.3")
}

#[unsafe(no_mangle)]
pub extern "C" fn parse(ptr: *const u8, len: usize) -> u64 {
  let input = if ptr.is_null() || len == 0 {
    ""
  } else {
    let bytes = unsafe { slice::from_raw_parts(ptr, len) };
    match std::str::from_utf8(bytes) {
      Ok(s) => s,
      Err(err) => {
        let json = serde_json::to_vec(&ParseResponse::Err(format!("Invalid UTF-8: {err}")))
          .unwrap_or_else(|_| b"{\"err\":\"Invalid UTF-8\"}".to_vec());
        return pack_bytes(&json);
      }
    }
  };

  let response = match parse_shell(input) {
    Ok(ast) => ParseResponse::Ok(ast),
    Err(err) => ParseResponse::Err(err.to_string()),
  };
  let json = serde_json::to_vec(&response)
    .unwrap_or_else(|err| format!("{{\"err\":\"Serialization failed: {err}\"}}").into_bytes());
  pack_bytes(&json)
}
