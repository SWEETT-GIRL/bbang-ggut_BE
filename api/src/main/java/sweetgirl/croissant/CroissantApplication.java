package sweetgirl.croissant;

import java.util.Arrays;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

import sweetgirl.imageworker.ImageWorkerApplication;

@SpringBootApplication
public class CroissantApplication {

	public static void main(String[] args) {
		if (args.length > 0 && "image-worker".equals(args[0])) {
			ImageWorkerApplication.run(Arrays.copyOfRange(args, 1, args.length));
			return;
		}
		SpringApplication.run(CroissantApplication.class, args);
	}

}
