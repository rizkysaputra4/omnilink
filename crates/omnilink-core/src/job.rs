//! Windows Job Object that kills a shell's whole process tree when the terminal is closed.
//!
//! Dropping a ConPTY child handle doesn't terminate anything, and shells routinely spawn
//! grandchildren (node, cargo, claude...). Assigning the shell to a job with
//! `KILL_ON_JOB_CLOSE` makes closing the handle tear the entire tree down.

#[cfg(windows)]
pub struct KillOnCloseJob(windows::Win32::Foundation::HANDLE);

// Safety: a job handle is a kernel object handle, usable from any thread.
#[cfg(windows)]
unsafe impl Send for KillOnCloseJob {}
#[cfg(windows)]
unsafe impl Sync for KillOnCloseJob {}

#[cfg(windows)]
impl KillOnCloseJob {
    pub fn for_process(pid: u32) -> anyhow::Result<Self> {
        use windows::{
            core::PCWSTR,
            Win32::{
                Foundation::CloseHandle,
                System::{
                    JobObjects::{
                        AssignProcessToJobObject, CreateJobObjectW,
                        JobObjectExtendedLimitInformation, SetInformationJobObject,
                        JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
                    },
                    Threading::{OpenProcess, PROCESS_SET_QUOTA, PROCESS_TERMINATE},
                },
            },
        };

        unsafe {
            let job = Self(CreateJobObjectW(None, PCWSTR::null())?);

            let mut info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION::default();
            info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            SetInformationJobObject(
                job.0,
                JobObjectExtendedLimitInformation,
                &info as *const _ as *const std::ffi::c_void,
                std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
            )?;

            let process = OpenProcess(PROCESS_SET_QUOTA | PROCESS_TERMINATE, false, pid)?;
            let assigned = AssignProcessToJobObject(job.0, process);
            let _ = CloseHandle(process);
            assigned?;
            Ok(job)
        }
    }
}

#[cfg(windows)]
impl Drop for KillOnCloseJob {
    fn drop(&mut self) {
        unsafe {
            let _ = windows::Win32::Foundation::CloseHandle(self.0);
        }
    }
}
