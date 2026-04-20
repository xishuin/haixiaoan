package com.example.fanzha.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.fanzha.MainActivity
import com.example.fanzha.databinding.ActivityLoginBinding

class LoginActivity : AppCompatActivity() {
    private lateinit var binding: ActivityLoginBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityLoginBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnLoginRegister.setOnClickListener {
            val phone = binding.etPhone.text.toString().trim()
            val pwd = binding.etPassword.text.toString().trim()

            if (phone.isEmpty()) {
                Toast.makeText(this, "请输入手机号", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (pwd.isEmpty()) {
                Toast.makeText(this, "请输入密码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            // 核心修复：通过Intent传递手机号到MainActivity
            val intent = Intent(this, MainActivity::class.java)
            intent.putExtra("USER_PHONE", phone)
            startActivity(intent)
            
            Toast.makeText(this, "登录成功，深度记忆已开启", Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}