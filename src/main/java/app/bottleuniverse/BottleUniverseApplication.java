package app.bottleuniverse;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class BottleUniverseApplication {

    public static void main(String[] args) {
        SpringApplication.run(BottleUniverseApplication.class, args);
    }
}
