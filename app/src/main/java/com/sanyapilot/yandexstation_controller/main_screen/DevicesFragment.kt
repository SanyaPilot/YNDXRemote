package com.sanyapilot.yandexstation_controller.main_screen

import android.os.Bundle
import androidx.fragment.app.Fragment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.sanyapilot.yandexstation_controller.R
import com.sanyapilot.yandexstation_controller.api.QuasarClient
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DevicesFragment : Fragment() {
    private lateinit var recycler: RecyclerView
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        // Inflate the layout for this fragment
        return inflater.inflate(R.layout.fragment_devices, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val appBarTitle = requireActivity().findViewById<TextView>(R.id.mainAppBarTitle)
        appBarTitle.text = getString(R.string.deviceList)
        recycler = requireView().findViewById(R.id.devicesRecycler)

        val swipeRefresh = view.findViewById<SwipeRefreshLayout>(R.id.swiperefresh)
        swipeRefresh.setOnRefreshListener {
            val main = requireActivity() as MainActivity
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    if (withContext(Dispatchers.IO) { main.fetchDevices() }) updateDeviceList()
                } finally {
                    swipeRefresh.isRefreshing = false
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        updateDeviceList()
    }

    override fun onDestroyView() {
        recycler.adapter = null
        super.onDestroyView()
    }

    private fun updateDeviceList() {
        val devices = QuasarClient.getDevices()
        val empty = if (devices.isEmpty()) View.VISIBLE else View.GONE
        requireView().findViewById<ImageView>(R.id.noDevicesImage).visibility = empty
        requireView().findViewById<TextView>(R.id.noDevicesText).visibility = empty
        recycler.visibility = if (devices.isEmpty()) View.GONE else View.VISIBLE
        recycler.layoutManager = LinearLayoutManager(requireContext())
        recycler.adapter = DevicesRecyclerAdapter(requireActivity(), devices)
    }
}
