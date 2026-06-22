package com.example.fishpondiot

import android.app.TimePickerDialog
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.example.fishpondiot.databinding.FragmentDashboardBinding
import com.google.firebase.database.*

class DashboardFragment : Fragment() {

    private var _binding: FragmentDashboardBinding? = null
    private val binding get() = _binding!!

    private lateinit var database: DatabaseReference
    private var isUpdatingUiFromDb = false

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        database = FirebaseDatabase
            .getInstance("https://pakaniwak-9e286-default-rtdb.asia-southeast1.firebasedatabase.app/")
            .reference

        setupRealtimeListener()
        setupControls()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private fun setupRealtimeListener() {
        database.addValueEventListener(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (!snapshot.exists()) {
                    Log.e("FirebaseData", "Database is empty at root")
                    binding.tvSystemStatus.text = "System : NO DATA"
                    return
                }

                Log.d("FirebaseData", "Data: ${snapshot.value}")

                val latest = snapshot.child("monitoring/latest")

                val temp = latest.child("temperature").value?.toString()?.toDoubleOrNull() ?: 0.0
                val feed = latest.child("feed_level").value?.toString()?.toIntOrNull() ?: 0
                val lampStatus = latest.child("lamp_status").getValue(String::class.java) ?: "OFF"
                val deviceId = latest.child("device_id").getValue(String::class.java) ?: "-"

                binding.tvTemperature.text = "Water Temp : $temp °C"
                binding.tvFeedLevel.text = "Feed Level : $feed %"
                binding.tvLampStatus.text = "Lamp Status : $lampStatus"

                val tempStatus = when {
                    temp <= 0.0 -> "NO DATA"
                    temp < 25.0 -> "COLD"
                    temp > 32.0 -> "HOT"
                    else -> "NORMAL"
                }
                binding.tvTempStatus.text = "Temp Status : $tempStatus"

                val isOnline = latest.exists() && deviceId != "-"
                binding.tvSystemStatus.text = "System : ${if (isOnline) "ONLINE" else "OFFLINE"}"

                val lampMode = snapshot.child("controls/lamp/mode").getValue(String::class.java) ?: "OFF"
                updateLampSelection(lampMode)

                val s1 = snapshot.child("schedules/feeding_time/schedule_1").getValue(String::class.java) ?: "07:00"
                val s2 = snapshot.child("schedules/feeding_time/schedule_2").getValue(String::class.java) ?: "17:00"
                binding.tvFeedingTime.text = s1
                binding.tvFeedingTime2.text = s2
            }

            override fun onCancelled(error: DatabaseError) {
                Log.e("FirebaseData", "Cancelled: ${error.message}")
                Toast.makeText(requireContext(), "Firebase Error: ${error.message}", Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun setupControls() {
        binding.btnManualFeed.setOnClickListener {
            database.child("controls/manual_feeding/trigger").setValue(true)
            database.child("ponds/pond_01/controls/manual_feeding/trigger").setValue(true)
            Toast.makeText(requireContext(), "Manual Feed Triggered", Toast.LENGTH_SHORT).show()
        }

        binding.rgLamp.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingUiFromDb) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.rbLampOn   -> "ON"
                R.id.rbLampOff  -> "OFF"
                R.id.rbLampAuto -> "AUTO"
                else            -> "OFF"
            }
            database.child("controls/lamp/mode").setValue(mode)
            database.child("ponds/pond_01/controls/lamp/mode").setValue(mode)
        }

        binding.tvFeedingTime.setOnClickListener {
            showTimePicker(binding.tvFeedingTime.text.toString()) { time ->
                database.child("schedules/feeding_time/schedule_1").setValue(time)
            }
        }

        binding.tvFeedingTime2.setOnClickListener {
            showTimePicker(binding.tvFeedingTime2.text.toString()) { time ->
                database.child("schedules/feeding_time/schedule_2").setValue(time)
            }
        }
    }

    private fun showTimePicker(currentTime: String, onTimeSelected: (String) -> Unit) {
        val parts  = currentTime.split(":")
        val hour   = parts.getOrNull(0)?.toIntOrNull() ?: 7
        val minute = parts.getOrNull(1)?.toIntOrNull() ?: 0
        TimePickerDialog(requireContext(), { _, h, m ->
            onTimeSelected(String.format("%02d:%02d", h, m))
        }, hour, minute, true).show()
    }

    private fun updateLampSelection(mode: String) {
        isUpdatingUiFromDb = true
        when (mode) {
            "ON"   -> binding.rbLampOn.isChecked   = true
            "OFF"  -> binding.rbLampOff.isChecked  = true
            "AUTO" -> binding.rbLampAuto.isChecked = true
        }
        isUpdatingUiFromDb = false
    }
}