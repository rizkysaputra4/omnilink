//! CPU, memory and GPU usage of this PC, sampled on demand for the phone.

use std::time::{Duration, Instant};

use nvml_wrapper::{enum_wrappers::device::TemperatureSensor, Nvml};
use serde::Serialize;

pub const SAMPLE_INTERVAL: Duration = Duration::from_secs(2);

#[derive(Serialize, Debug, Clone, PartialEq)]
pub struct GpuStats {
    pub name: String,
    pub util: u32,
    pub mem_used: u64,
    pub mem_total: u64,
    pub temp: Option<u32>,
}

#[derive(Serialize, Debug, Clone, PartialEq)]
pub struct SystemStats {
    pub cpu: f32,
    pub mem_used: u64,
    pub mem_total: u64,
    /// Empty when there is no NVIDIA GPU or driver.
    pub gpus: Vec<GpuStats>,
}

pub struct Sampler {
    nvml: Option<Nvml>,
    last_cpu: Option<(u64, u64)>,
    pub last_sample: Option<Instant>,
}

impl Default for Sampler {
    fn default() -> Self {
        Self { nvml: Nvml::init().ok(), last_cpu: cpu_times(), last_sample: None }
    }
}

impl Sampler {
    pub fn sample(&mut self) -> SystemStats {
        let now = cpu_times();
        let cpu = match (self.last_cpu, now) {
            (Some((idle0, total0)), Some((idle1, total1))) if total1 > total0 => {
                let idle = idle1.saturating_sub(idle0) as f32;
                (100.0 * (1.0 - idle / (total1 - total0) as f32)).clamp(0.0, 100.0)
            }
            _ => 0.0,
        };
        self.last_cpu = now;
        self.last_sample = Some(Instant::now());
        let (mem_used, mem_total) = memory();
        SystemStats { cpu, mem_used, mem_total, gpus: self.gpus() }
    }

    fn gpus(&self) -> Vec<GpuStats> {
        let Some(nvml) = &self.nvml else { return Vec::new() };
        (0..nvml.device_count().unwrap_or(0))
            .filter_map(|i| {
                let dev = nvml.device_by_index(i).ok()?;
                let mem = dev.memory_info().ok()?;
                Some(GpuStats {
                    name: dev.name().unwrap_or_else(|_| format!("GPU {i}")),
                    util: dev.utilization_rates().ok()?.gpu,
                    mem_used: mem.used,
                    mem_total: mem.total,
                    temp: dev.temperature(TemperatureSensor::Gpu).ok(),
                })
            })
            .collect()
    }
}

/// (idle, total) CPU time since boot, summed over all cores.
#[cfg(windows)]
fn cpu_times() -> Option<(u64, u64)> {
    use windows::Win32::{Foundation::FILETIME, System::Threading::GetSystemTimes};
    let (mut idle, mut kernel, mut user) = (FILETIME::default(), FILETIME::default(), FILETIME::default());
    unsafe { GetSystemTimes(Some(&mut idle), Some(&mut kernel), Some(&mut user)).ok()? };
    let ticks = |t: FILETIME| (u64::from(t.dwHighDateTime) << 32) | u64::from(t.dwLowDateTime);
    // Kernel time already includes idle time.
    Some((ticks(idle), ticks(kernel) + ticks(user)))
}

#[cfg(windows)]
fn memory() -> (u64, u64) {
    use windows::Win32::System::SystemInformation::{GlobalMemoryStatusEx, MEMORYSTATUSEX};
    let mut m = MEMORYSTATUSEX {
        dwLength: std::mem::size_of::<MEMORYSTATUSEX>() as u32,
        ..Default::default()
    };
    match unsafe { GlobalMemoryStatusEx(&mut m) } {
        Ok(()) => (m.ullTotalPhys - m.ullAvailPhys, m.ullTotalPhys),
        Err(_) => (0, 0),
    }
}

#[cfg(not(windows))]
fn cpu_times() -> Option<(u64, u64)> {
    None
}

#[cfg(not(windows))]
fn memory() -> (u64, u64) {
    (0, 0)
}

#[cfg(all(test, windows))]
mod tests {
    use super::*;

    #[test]
    fn samples_are_plausible() {
        let mut s = Sampler::default();
        std::thread::sleep(Duration::from_millis(200));
        let stats = s.sample();
        println!("{}", serde_json::to_string(&stats).unwrap());
        assert!((0.0..=100.0).contains(&stats.cpu));
        assert!(stats.mem_used > 0 && stats.mem_used < stats.mem_total);
        for gpu in stats.gpus {
            assert!(gpu.util <= 100 && gpu.mem_used <= gpu.mem_total);
        }
    }
}
