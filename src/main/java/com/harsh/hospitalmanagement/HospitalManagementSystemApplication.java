package com.harsh.hospitalmanagement;

import com.harsh.hospitalmanagement.config.safety.StartupSafetyPolicy;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
public class HospitalManagementSystemApplication {

	@Configuration(proxyBeanMethods = false)
	@EnableScheduling
	@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
	static class WebSchedulingConfiguration {
	}

	public static void main(String[] args) {
		ConfigurableApplicationContext context =
				SpringApplication.run(HospitalManagementSystemApplication.class, args);
		if (StartupSafetyPolicy.isProvisioningRun(context.getEnvironment())) {
			int exitCode = SpringApplication.exit(context);
			System.exit(exitCode);
		}
	}

}
