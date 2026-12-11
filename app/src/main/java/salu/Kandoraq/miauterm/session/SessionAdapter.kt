package salu.Kandoraq.miauterm.session

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import salu.Kandoraq.Miauterm.databinding.ItemSessionBinding
import salu.Kandoraq.miauterm.view.Chrome

class SessionAdapter(
    private val sessionManager: SessionManager,
    private val onSelect: (Int) -> Unit,
    private val onClose: (Int) -> Unit,
    private val onRename: (Int) -> Unit
) : RecyclerView.Adapter<SessionAdapter.ViewHolder>() {

    class ViewHolder(val binding: ItemSessionBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemSessionBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val isActive = position == sessionManager.currentSessionIndex
        val binding = holder.binding
        val p = Chrome.palette

        val session = synchronized(sessionManager.sessions) { sessionManager.sessions.getOrNull(position) }
        binding.sessionLabelText.text = session?.sessionName?.takeIf { it.isNotBlank() }
            ?: holder.itemView.context.getString(salu.Kandoraq.Miauterm.R.string.session_label, position + 1)

        binding.sessionItemRoot.background = Chrome.flatPressable(
            if (isActive) p.raised else p.bar,
            p.raisedHigh
        )
        binding.sessionItemRoot.contentDescription = if (isActive) "${binding.sessionLabelText.text}, selected" else binding.sessionLabelText.text
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            binding.sessionItemRoot.stateDescription = if (isActive) holder.itemView.context.getString(salu.Kandoraq.Miauterm.R.string.session_selected) else ""
        }
        binding.btnSessionClose.isFocusable = true
        binding.btnSessionClose.isClickable = true
        binding.btnSessionClose.background = Chrome.flatPressable(Color.TRANSPARENT, p.raisedHigh)
        binding.btnSessionClose.stateListAnimator = null
        binding.btnSessionClose.elevation = 0f
        binding.sessionCursor.visibility = if (isActive) View.VISIBLE else View.INVISIBLE
        binding.sessionCursor.setBackgroundColor(p.accent)
        binding.sessionLabelText.setTextColor(if (isActive) p.text else p.textDim)

        binding.btnSessionClose.visibility = View.VISIBLE
        binding.btnSessionClose.imageTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_pressed), intArrayOf()),
            intArrayOf(p.danger, p.textFaint)
        )
        binding.btnSessionClose.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onClose(pos)
            }
        }

        binding.sessionItemRoot.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onSelect(pos)
            }
        }
        binding.sessionItemRoot.setOnLongClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onRename(pos)
            true
        }
    }

    override fun getItemCount(): Int = sessionManager.sessionCount()
}
