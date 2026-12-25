use crate::ipc;
use std::collections::BTreeSet;
use std::fs;
use std::os::unix::process::CommandExt;
use std::path::Path;
use std::process::Command;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CpuTopology {
    pub little_cores: Vec<usize>,
    pub big_cores: Vec<usize>,
    pub prime_cores: Vec<usize>,
}

impl CpuTopology {
    pub fn all_cores(&self) -> Vec<usize> {
        let mut v = Vec::new();
        v.extend_from_slice(&self.little_cores);
        v.extend_from_slice(&self.big_cores);
        v.extend_from_slice(&self.prime_cores);
        v.sort_unstable();
        v.dedup();
        v
    }
}

/// Parses Linux cpufreq sysfs topology (`cpuN/cpufreq/cpuinfo_max_freq`) into Little/Big/Prime clusters.
pub fn parse_cpu_topology(sysfs_cpu_root: &Path) -> CpuTopology {
    let mut entries: Vec<(usize, u64)> = Vec::new();
    if let Ok(rd) = fs::read_dir(sysfs_cpu_root) {
        for item in rd.flatten() {
            let name = item.file_name().to_string_lossy().into_owned();
            if let Some(num_str) = name.strip_prefix("cpu") {
                if !num_str.is_empty() && num_str.chars().all(|c| c.is_ascii_digit()) {
                    if let Ok(cpu_id) = num_str.parse::<usize>() {
                        let freq_path = item.path().join("cpufreq").join("cpuinfo_max_freq");
                        if let Ok(raw) = fs::read_to_string(&freq_path) {
                            if let Ok(freq) = raw.trim().parse::<u64>() {
                                entries.push((cpu_id, freq));
                            }
                        }
                    }
                }
            }
        }
    }

    if entries.is_empty() {
        return CpuTopology {
            little_cores: Vec::new(),
            big_cores: Vec::new(),
            prime_cores: Vec::new(),
        };
    }

    entries.sort_by_key(|&(id, _)| id);
    let unique_freqs: Vec<u64> = entries
        .iter()
        .map(|&(_, f)| f)
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();

    let mut little = Vec::new();
    let mut big = Vec::new();
    let mut prime = Vec::new();

    match unique_freqs.len() {
        1 => {
            for (id, _) in entries {
                big.push(id);
            }
        }
        2 => {
            let low = unique_freqs[0];
            for (id, f) in entries {
                if f == low {
                    little.push(id);
                } else {
                    big.push(id);
                }
            }
        }
        _ => {
            let low = unique_freqs[0];
            let max = *unique_freqs.last().unwrap();
            for (id, f) in entries {
                if f == low {
                    little.push(id);
                } else if f == max {
                    prime.push(id);
                } else {
                    big.push(id);
                }
            }
        }
    }

    CpuTopology {
        little_cores: little,
        big_cores: big,
        prime_cores: prime,
    }
}

/// Selects target CPU affinity cores honoring thermal throttling state:
/// - thermal_level 0..=1 (NONE/MODERATE): Big + Prime cores
/// - thermal_level 2 (SEVERE): drop Prime cores, pin to Big cores
/// - thermal_level >= 3 (CRITICAL+): allow Little + Big (no Prime) to prevent thermal cliff
pub fn select_affinity_cores(topo: &CpuTopology, thermal_level: u8) -> Vec<usize> {
    let selected = if thermal_level <= 1 {
        let mut v = topo.big_cores.clone();
        v.extend_from_slice(&topo.prime_cores);
        v
    } else if thermal_level == 2 {
        if !topo.big_cores.is_empty() {
            topo.big_cores.clone()
        } else {
            topo.little_cores.clone()
        }
    } else {
        let mut v = topo.little_cores.clone();
        v.extend_from_slice(&topo.big_cores);
        v
    };

    if selected.is_empty() {
        topo.all_cores()
    } else {
        selected
    }
}

fn read_thermal_level(prefix: &Path) -> u8 {
    let thermal_file = std::env::var_os("TMPDIR")
        .map(std::path::PathBuf::from)
        .unwrap_or_else(|| prefix.join("tmp"))
        .join("thermal.state");
    fs::read_to_string(thermal_file)
        .ok()
        .and_then(|s| s.trim().parse::<u8>().ok())
        .unwrap_or(0)
}

pub fn apply_affinity_for_current_process(cores: &[usize]) -> Result<(), String> {
    if cores.is_empty() {
        return Ok(());
    }
    #[cfg(target_os = "linux")]
    {
        unsafe {
            let mut set: libc::cpu_set_t = std::mem::zeroed();
            libc::CPU_ZERO(&mut set);
            for &cpu in cores {
                if cpu < libc::CPU_SETSIZE as usize {
                    libc::CPU_SET(cpu, &mut set);
                }
            }
            let rc = libc::sched_setaffinity(0, std::mem::size_of::<libc::cpu_set_t>(), &set);
            if rc != 0 {
                return Err(format!(
                    "sched_setaffinity failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
        }
    }
    #[cfg(target_os = "android")]
    {
        unsafe {
            let mut set: libc::cpu_set_t = std::mem::zeroed();
            libc::CPU_ZERO(&mut set);
            for &cpu in cores {
                if cpu < libc::CPU_SETSIZE as usize {
                    libc::CPU_SET(cpu, &mut set);
                }
            }
            let rc = libc::sched_setaffinity(0, std::mem::size_of::<libc::cpu_set_t>(), &set);
            if rc != 0 {
                return Err(format!(
                    "sched_setaffinity failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
        }
    }
    Ok(())
}

pub fn run_perf_run(args: &[String]) -> i32 {
    if args.is_empty() {
        eprintln!("Usage: perf-run <command> [args...]");
        return 2;
    }
    let prefix = ipc::default_prefix();
    let topo = parse_cpu_topology(Path::new("/sys/devices/system/cpu"));
    let thermal_level = read_thermal_level(&prefix);
    let cores = select_affinity_cores(&topo, thermal_level);

    if let Err(err) = apply_affinity_for_current_process(&cores) {
        eprintln!("[perf-run] warning: {err}");
    } else if !cores.is_empty() {
        eprintln!(
            "[perf-run] thermal_level={thermal_level}, pinned to cores={cores:?}"
        );
    }

    let err = Command::new(&args[0]).args(&args[1..]).exec();
    eprintln!("[perf-run] exec failed for '{}': {err}", args[0]);
    127
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn write_cpu(root: &Path, id: usize, max_freq: u64) {
        let dir = root.join(format!("cpu{id}")).join("cpufreq");
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("cpuinfo_max_freq"), max_freq.to_string()).unwrap();
    }

    #[test]
    fn parses_tri_cluster_soc_and_drops_prime_when_hot() {
        let dir = tempdir().unwrap();
        // 4 Little (1.8 GHz), 3 Big (2.8 GHz), 1 Prime (3.3 GHz)
        for id in 0..4 {
            write_cpu(dir.path(), id, 1_800_000);
        }
        for id in 4..7 {
            write_cpu(dir.path(), id, 2_800_000);
        }
        write_cpu(dir.path(), 7, 3_300_000);

        let topo = parse_cpu_topology(dir.path());
        assert_eq!(topo.little_cores, vec![0, 1, 2, 3]);
        assert_eq!(topo.big_cores, vec![4, 5, 6]);
        assert_eq!(topo.prime_cores, vec![7]);

        assert_eq!(select_affinity_cores(&topo, 0), vec![4, 5, 6, 7]);
        assert_eq!(select_affinity_cores(&topo, 1), vec![4, 5, 6, 7]);
        assert_eq!(select_affinity_cores(&topo, 2), vec![4, 5, 6]);
        assert_eq!(select_affinity_cores(&topo, 3), vec![0, 1, 2, 3, 4, 5, 6]);
    }
}
